package a509.sai42.notice.structuring;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.structuring.PostprocessRequest.Extraction;
import a509.sai42.notice.structuring.PostprocessRequest.RequestedInput;
import a509.sai42.notice.structuring.PostprocessRequest.SourceBlock;
import a509.sai42.notice.structuring.PostprocessRequest.SourceDocument;
import a509.sai42.notice.structuring.PostprocessRequest.SourceManifest;
import a509.sai42.notice.structuring.PostprocessRequest.Stages;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 ① 요청 만들기(AI 11-09 계약 {@code postprocess/v1}, 매핑표 9.3): 공고 버전(003)의 입력 선택(S1)과 현재 파싱 결과(P)에서
 * {@link PostprocessRequest}(준비 요청 — 두 단계 모두 NOT_CALLED_YET)를 만든다. 쓰기는 하지 않는다.
 *
 * <ul>
 *   <li><b>DOCUMENT</b>: S1 항목 키 {@code PARSE:<prs-…>}로 P를 찾는다. P는 이 003의 문서여야 하고 그 문서의 현재 P여야 한다. 블록은 P
 *       본문(AI 파싱 응답 원문)의 {@code parsedDocument.blocks}를 빈 블록까지 그대로 보내고 {@code blocksSha256}·{@code blockCount}도
 *       P 원값을 쓴다(009에는 빈 블록이 없어 009로 다시 만들면 AI 블록 해시와 달라짐). 본문이 정리(purge)됐으면 만들지 않는다.</li>
 *   <li><b>지문</b>: DOCUMENT의 {@code contentFingerprint} = P {@code input_file_sha256}(= fileSha256). S1에 지문이 있으면 같아야
 *       한다(P 결과 지문·R 지문을 넣은 S1은 거절).</li>
 *   <li><b>BODY·API_COMPONENT</b>: 문서·버전·P는 null, 지문은 S1 값(64자 소문자 16진). 지금 AI는 NOT_PROCESSED로 돌려준다.</li>
 *   <li><b>필수 영역</b>: S1 {@code requiredness = REQUIRED}인 항목의 기대 영역을 영역 코드로 바꾼다(그 밖은 빈 배열).
 *       BE2 TASK 영역은 과업·산출물(011 TASK·DELIVERABLE)을 함께 담으므로 T·D 둘 다로 바꾼다.</li>
 *   <li>문서 입력이 하나도 없으면 만들지 않는다(계약: 문서 최소 1건, 가짜 문서 금지).</li>
 * </ul>
 */
@Component
public class PostprocessRequestBuilder {

	static final String DOCUMENT = "DOCUMENT";
	static final String PARSE_KEY_PREFIX = "PARSE:";
	private static final Set<String> NON_DOCUMENT = Set.of("BODY", "API_COMPONENT");
	private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
	private static final Map<String, List<String>> AREA_CODES = Map.of(
		"OVERVIEW", List.of("O"), "ELIGIBILITY", List.of("E"), "TASK", List.of("T", "D"), "EVALUATION", List.of("V"),
		"BID_SUBMISSION", List.of("S"), "SUBMISSION", List.of("S"), "DELIVERABLE", List.of("D"));

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	public PostprocessRequestBuilder(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @param revisionId           구조화할 공고 버전(003)
	 * @param inputSelectionId     그 003의 S1
	 * @param structuringAttemptId BE 시도 id(새 시도면 AI가 새 resultId를 만든다)
	 * @param extraction           AI spec 조회로 받은 프롬프트 버전
	 * @throws NotBuildable 만들 수 없는 이유(코드)
	 */
	@Transactional(readOnly = true)
	public PostprocessRequest build(UUID revisionId, UUID inputSelectionId, String structuringAttemptId,
		Extraction extraction) {
		Map<String, Object> revision = jdbc.queryForList("""
			SELECT notice_title, revision_no FROM opportunity_revision WHERE id = :rev
			""", new MapSqlParameterSource("rev", revisionId)).stream().findFirst()
			.orElseThrow(() -> new NotBuildable("REVISION_NOT_FOUND", revisionId.toString()));
		long contentVersion = ((Number) revision.get("revision_no")).longValue();
		List<Map<String, Object>> items = jdbc.queryForList("""
			SELECT i.input_key, i.input_kind, i.content_fingerprint, i.requiredness, i.expected_areas_json::text AS areas
			FROM notice_input_selection_item i JOIN notice_input_selection s ON s.id = i.input_selection_id
			WHERE s.id = :sel AND s.opportunity_revision_id = :rev
			ORDER BY i.input_key
			""", new MapSqlParameterSource("sel", inputSelectionId).addValue("rev", revisionId));
		if (items.isEmpty()) {
			throw new NotBuildable("SELECTION_NOT_FOUND", inputSelectionId.toString());
		}
		List<SourceDocument> documents = new ArrayList<>();
		List<SourceBlock> blocks = new ArrayList<>();
		List<RequestedInput> inputs = new ArrayList<>();
		Set<String> seenDocuments = new LinkedHashSet<>();
		for (Map<String, Object> item : items) {
			String key = (String) item.get("input_key");
			String kind = (String) item.get("input_kind");
			String fingerprint = (String) item.get("content_fingerprint");
			List<String> required = "REQUIRED".equals(item.get("requiredness"))
				? areaCodes(key, (String) item.get("areas")) : List.of();
			if (DOCUMENT.equals(kind)) {
				Parsed p = parsed(revisionId, key);
				if (fingerprint != null && !fingerprint.equals(p.fileSha256())) {
					throw new NotBuildable("FINGERPRINT_MISMATCH", key);
				}
				if (!seenDocuments.add(p.documentId())) {
					throw new NotBuildable("DUPLICATE_DOCUMENT", key);
				}
				documents.add(new SourceDocument(p.documentId(), contentVersion, p.parseResultId(), p.format(),
					p.fileSha256(), p.parserVersion(), p.documentStatus(), p.blocksSha256(), p.blockCount()));
				blocks.addAll(blocks(p, contentVersion));
				inputs.add(new RequestedInput(key, DOCUMENT, p.documentId(), contentVersion, p.parseResultId(),
					p.fileSha256(), required, PostprocessRequest.SCOPE_VERSION));
			} else if (NON_DOCUMENT.contains(kind)) {
				if (fingerprint == null || !SHA256.matcher(fingerprint).matches()) {
					throw new NotBuildable("INVALID_FINGERPRINT", key);
				}
				inputs.add(new RequestedInput(key, kind, null, null, null, fingerprint, required,
					PostprocessRequest.SCOPE_VERSION));
			} else {
				throw new NotBuildable("UNKNOWN_INPUT_KIND", key);
			}
		}
		if (documents.isEmpty()) {
			throw new NotBuildable("NO_DOCUMENT_INPUT", inputSelectionId.toString());
		}
		// AI 보호 경계가 UUID를 기계 식별자로 인식한다. 접두사를 붙이면 숫자 구간이 개인정보로 오인될 수 있다.
		return new PostprocessRequest(structuringAttemptId, extraction.schemaMajor(), revisionId.toString(),
			structuringAttemptId, extraction, PostprocessRequest.AREAS, PostprocessRequest.SOURCE_SCOPE_FULL,
			new SourceManifest((String) revision.get("notice_title"), documents), blocks, Stages.notCalledYet(), inputs);
	}

	private Parsed parsed(UUID revisionId, String inputKey) {
		if (!inputKey.startsWith(PARSE_KEY_PREFIX)) {
			throw new NotBuildable("INVALID_DOCUMENT_INPUT_KEY", inputKey);
		}
		String prs = inputKey.substring(PARSE_KEY_PREFIX.length());
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT p.id, p.parse_result_id, p.document_id, p.input_format, p.input_file_sha256, p.pipeline_version,
			       -- 운영자가 OCR 미검증 쪽을 모두 확인한 파싱 결과만 완전히 읽은 문서로 보낸다(V202611141600_02). 저장 값은 그대로다.
			       CASE WHEN p.document_status = 'PARTIAL' AND fn_be2_parse_ocr_confirmed(p.id) THEN 'PARSED'
			            ELSE p.document_status END AS document_status,
			       p.blocks_sha256, p.block_count, b.body_text, b.purged_at,
			       EXISTS (SELECT 1 FROM notice_document_current_parse c
			               WHERE c.document_id = p.document_id AND c.parse_result_id = p.id) AS current
			FROM notice_document_parse_result p
			JOIN document d ON d.id = p.document_id AND d.opportunity_revision_id = :rev
			LEFT JOIN notice_document_parse_body b ON b.parse_result_id = p.id
			WHERE p.parse_result_id = :prs
			""", new MapSqlParameterSource("prs", prs).addValue("rev", revisionId));
		if (rows.isEmpty()) {
			throw new NotBuildable("PARSE_RESULT_NOT_FOUND", inputKey);
		}
		Map<String, Object> row = rows.getFirst();
		if (!Boolean.TRUE.equals(row.get("current"))) {
			throw new NotBuildable("PARSE_RESULT_NOT_CURRENT", inputKey);
		}
		if (row.get("body_text") == null || row.get("purged_at") != null) {
			throw new NotBuildable("PARSE_BODY_UNAVAILABLE", inputKey);
		}
		return new Parsed(row.get("document_id").toString(), (String) row.get("parse_result_id"),
			(String) row.get("input_format"), (String) row.get("input_file_sha256"), (String) row.get("pipeline_version"),
			(String) row.get("document_status"), (String) row.get("blocks_sha256"), ((Number) row.get("block_count")).intValue(),
			(String) row.get("body_text"));
	}

	/** P 본문 {@code parsedDocument.blocks}를 그대로 옮긴다(빈 블록 포함). */
	private List<SourceBlock> blocks(Parsed p, long contentVersion) {
		JsonNode root = jsonMapper.readTree(p.bodyText());
		JsonNode raw = root.path("parsedDocument").path("blocks");
		if (!raw.isArray() || raw.size() != p.blockCount()) {
			throw new NotBuildable("PARSE_BODY_BLOCKS_MISMATCH", PARSE_KEY_PREFIX + p.parseResultId());
		}
		List<SourceBlock> result = new ArrayList<>();
		for (JsonNode b : raw) {
			// 원문을 바꾸지 않는다: text·location이 없거나 형식이 다르면 만들지 않는다(null·누락·빈 객체를 서로 바꾸지 않음)
			if (!b.path("blockId").isString() || !b.path("text").isString() || !b.path("location").isObject()) {
				throw new NotBuildable("PARSE_BODY_BLOCK_INVALID", PARSE_KEY_PREFIX + p.parseResultId());
			}
			String text = b.get("text").asString();
			result.add(new SourceBlock(b.get("blockId").asString(), p.documentId(),
				b.path("order").isIntegralNumber() ? b.path("order").asInt() : null,
				b.path("kind").isString() ? b.path("kind").asString() : null, b.get("location").deepCopy(), text,
				sha256(text), null, contentVersion, p.parseResultId()));
		}
		return result;
	}

	/** S1 기대 영역 이름 → 계약 영역 코드(O·E·T·V·S·D 순). 모르는 영역이면 null. S2가 처리 범위를 대조할 때도 쓴다. */
	static List<String> codesOf(List<String> areas) {
		Set<String> codes = new LinkedHashSet<>();
		for (String area : areas) {
			if (PostprocessRequest.AREAS.contains(area)) {
				codes.add(area);
			} else if (AREA_CODES.containsKey(area)) {
				codes.addAll(AREA_CODES.get(area));
			} else {
				return null;
			}
		}
		return PostprocessRequest.AREAS.stream().filter(codes::contains).toList();
	}

	private List<String> areaCodes(String key, String areasJson) {
		List<String> areas = List.of(jsonMapper.readValue(areasJson, String[].class));
		Set<String> codes = new LinkedHashSet<>();
		for (String area : areas) {
			if (PostprocessRequest.AREAS.contains(area)) {
				codes.add(area);
				continue;
			}
			List<String> mapped = AREA_CODES.get(area);
			if (mapped == null) {
				throw new NotBuildable("UNKNOWN_AREA", key + ":" + area);
			}
			codes.addAll(mapped);
		}
		return PostprocessRequest.AREAS.stream().filter(codes::contains).toList();
	}

	static String sha256(String text) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
				.digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private record Parsed(String documentId, String parseResultId, String format, String fileSha256,
						  String parserVersion, String documentStatus, String blocksSha256, int blockCount, String bodyText) {
	}

	/** 요청을 만들 수 없음. {@code code}: REVISION_NOT_FOUND·SELECTION_NOT_FOUND·NO_DOCUMENT_INPUT·PARSE_RESULT_NOT_FOUND·
	 * PARSE_RESULT_NOT_CURRENT·PARSE_BODY_UNAVAILABLE·PARSE_BODY_BLOCKS_MISMATCH·PARSE_BODY_BLOCK_INVALID·FINGERPRINT_MISMATCH·INVALID_FINGERPRINT·
	 * DUPLICATE_DOCUMENT·UNKNOWN_INPUT_KIND·INVALID_DOCUMENT_INPUT_KEY·UNKNOWN_AREA */
	public static class NotBuildable extends IllegalStateException {

		private final String code;

		public NotBuildable(String code, String detail) {
			super(code + ": " + detail);
			this.code = code;
		}

		public String code() {
			return code;
		}
	}
}
