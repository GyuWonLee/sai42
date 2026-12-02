package a509.sai42.notice.structuring;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.structuring.NoticeAdoptionService.InputItem;

/**
 * 입력 선택(S1) 자동 규칙 — 검수 담당·화면이 생기기 전까지 쓰는 규칙(BE3·AI 11-11 합의).
 *
 * <ul>
 *   <li><b>규칙 {@value #POLICY_VERSION}</b>: 공고 확정 버전의 살아 있는(ACTIVE) 문서 전체를 고정하고 모두 필수(REQUIRED)로 둔다.
 *       문서 하나가 입력 하나({@code PARSE:<parseResultId>}, 종류 DOCUMENT, 지문 = 파일 SHA-256, 기대 영역 전체)다.
 *       본문(BODY)·API 구성요소(API_COMPONENT)는 넣지 않는다. 역할(규격서·공고서)로 고르지 않는다(앞선 "역할 미분류 보류" 대체).</li>
 *   <li><b>보류</b>: 문서가 0건이거나, 하나라도 내려받기 실패·대기, 파싱 실패·대기·진행 중, 미지원 형식, 부분 처리(PARTIAL),
 *       현재 파싱 결과 없음이면 S1을 만들지 않는다. 보류 사유는 문서 사유 중 {@link #REASON_ORDER} 앞쪽 것 하나다
 *       (오래 남는 실패를 먼저, 곧 풀리는 대기를 뒤에).</li>
 *   <li>같은 문서·같은 현재 파싱이면 같은 S1(내용 해시 재사용). 문서나 파싱이 바뀌면 새 S1 → 새 묶음·새 채택.</li>
 * </ul>
 * 보류 판정식({@link #DOCUMENT_REASON_SQL})은 보류 사유별 건수 조회({@link NoticeStructuringHoldQuery})와 같이 쓴다.
 */
@Service
public class InputSelectionAutoRule {

	public static final String POLICY_VERSION = "input-select-auto/v1";

	/** 문서 하나가 기대하는 영역: 전체(후처리 요청에서 O·E·T·D·V·S로 바뀐다). */
	static final List<String> EXPECTED_AREAS = List.of("OVERVIEW", "ELIGIBILITY", "TASK", "EVALUATION", "BID_SUBMISSION");

	public static final String NO_DOCUMENTS = "NO_DOCUMENTS";

	/** 문서 보류 사유. 앞쪽이 먼저 보고된다. */
	public static final List<String> REASON_ORDER = List.of(
		"DOCUMENT_DOWNLOAD_FAILED", "DOCUMENT_PARSE_FAILED", "DOCUMENT_UNSUPPORTED_FORMAT", "DOCUMENT_PARSE_PARTIAL",
		"DOCUMENT_NO_CURRENT_PARSE", "DOCUMENT_PARSE_STALE", "DOCUMENT_DOWNLOAD_PENDING", "DOCUMENT_PARSE_PENDING");

	/**
	 * 문서 한 건의 보류 사유(없으면 NULL). 별칭: 문서 {@code d}, 현재 파싱 결과 {@code p}(LEFT JOIN, 없으면 NULL).
	 * 파싱 결과의 document_status·coverage_state까지 본다(document.extraction_status가 SUCCEEDED여도 결과가 부분이면 보류).
	 * 예외는 하나: 남은 누락이 모두 OCR_TEXT_UNVERIFIED이고 운영자가 그 쪽을 모두 확인한 파싱 결과(fn_be2_parse_ocr_confirmed).
	 */
	static final String DOCUMENT_REASON_SQL = """
		CASE
		  WHEN d.download_status IN ('FAILED', 'URL_INVALID') THEN 'DOCUMENT_DOWNLOAD_FAILED'
		  WHEN d.download_status = 'PENDING' THEN 'DOCUMENT_DOWNLOAD_PENDING'
		  WHEN d.extraction_status = 'FAILED' THEN 'DOCUMENT_PARSE_FAILED'
		  WHEN d.extraction_status = 'UNSUPPORTED_FORMAT' THEN 'DOCUMENT_UNSUPPORTED_FORMAT'
		  WHEN d.extraction_status IN ('NOT_STARTED', 'RUNNING') THEN 'DOCUMENT_PARSE_PENDING'
		  WHEN d.extraction_status = 'PARTIAL' THEN 'DOCUMENT_PARSE_PARTIAL'
		  WHEN p.id IS NULL THEN 'DOCUMENT_NO_CURRENT_PARSE'
		  WHEN p.input_file_sha256 IS DISTINCT FROM d.content_hash THEN 'DOCUMENT_PARSE_STALE'
		  WHEN p.document_status = 'PARSE_FAILED' THEN 'DOCUMENT_PARSE_FAILED'
		  WHEN p.document_status = 'UNSUPPORTED_FORMAT' THEN 'DOCUMENT_UNSUPPORTED_FORMAT'
		  WHEN (p.document_status <> 'PARSED' OR p.coverage_state <> 'COMPLETE')
		       AND NOT fn_be2_parse_ocr_confirmed(p.id) THEN 'DOCUMENT_PARSE_PARTIAL'
		END""";

	/** 살아 있는 문서와 현재 파싱 결과(별칭 d·c·p). 버전 id는 {@code :rev}가 아니라 호출하는 쪽이 조건으로 붙인다. */
	static final String DOCUMENTS_FROM_SQL = """
		document d
		LEFT JOIN notice_document_current_parse c ON c.document_id = d.id
		LEFT JOIN notice_document_parse_result p ON p.id = c.parse_result_id AND p.document_id = d.id""";

	public enum Status {
		/** S1을 만들었다(또는 같은 내용이 있어 재사용) */
		SELECTED,
		/** 보류: S1을 만들지 않았다 */
		HELD
	}

	/**
	 * @param holdReason       HELD일 때 대표 사유({@link #NO_DOCUMENTS} 또는 {@link #REASON_ORDER} 중 하나)
	 * @param inputSelectionId SELECTED일 때만 S1 id
	 * @param documentCount    살아 있는 문서 수
	 * @param documentReasons  보류 사유별 문서 수(보류 사유가 없는 문서는 세지 않음)
	 */
	public record Result(Status status, String holdReason, UUID inputSelectionId, int documentCount,
						 Map<String, Integer> documentReasons) {

		public boolean selected() {
			return status == Status.SELECTED;
		}
	}

	private record Doc(UUID documentId, String reason, String parseResultId, String fileSha256) {
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeAdoptionService adoption;

	public InputSelectionAutoRule(NamedParameterJdbcTemplate jdbc, NoticeAdoptionService adoption) {
		this.jdbc = jdbc;
		this.adoption = adoption;
	}

	/** 판정만 한다(S1을 만들지 않음). */
	@Transactional(readOnly = true)
	public Result evaluate(UUID revisionId) {
		return evaluate(revisionId, documents(revisionId));
	}

	/** 보류가 아니면 S1을 만든다(같은 내용이면 재사용). 공고 확정 버전이 아니면 {@link NoticeAdoptionService}가 거절한다. */
	@Transactional
	public Result select(UUID revisionId) {
		List<Doc> docs = documents(revisionId);
		Result judged = evaluate(revisionId, docs);
		if (!judged.selected()) {
			return judged;
		}
		List<InputItem> items = docs.stream()
			.map(d -> new InputItem(PostprocessRequestBuilder.PARSE_KEY_PREFIX + d.parseResultId(),
				PostprocessRequestBuilder.DOCUMENT, d.fileSha256(), "REQUIRED", EXPECTED_AREAS, null, null))
			.toList();
		UUID selection = adoption.inputSelection(revisionId, POLICY_VERSION, items.size(), items);
		return new Result(Status.SELECTED, null, selection, docs.size(), Map.of());
	}

	/** 채택·승인 때 쓰는 보류 코드: 지금 문서로 다시 고르면 주어진 S1과 다르다(시도 중 문서가 늘거나 다시 파싱됨). */
	public static final String INPUT_SELECTION_STALE = "INPUT_SELECTION_STALE";

	/**
	 * 주어진 S1이 지금 문서로 다시 고른 S1과 같은지(입력 키·지문 집합). 지금 문서가 보류면 false. 채택 직전과 자동 승인 직전에 불러
	 * "S1 = 살아 있는 문서 전체" 규칙이 채택 시점에도 지켜지는지 확인한다(리뷰 지적: 시도 중 새 문서가 들어오면 옛 S1로 채택·승인됨).
	 */
	@Transactional(readOnly = true)
	public boolean matchesCurrent(UUID revisionId, UUID inputSelectionId) {
		List<Doc> docs = documents(revisionId);
		if (!evaluate(revisionId, docs).selected()) {
			return false;
		}
		Map<String, String> current = new java.util.TreeMap<>();
		docs.forEach(d -> current.put(PostprocessRequestBuilder.PARSE_KEY_PREFIX + d.parseResultId(), d.fileSha256()));
		Map<String, String> selected = new java.util.TreeMap<>();
		jdbc.query("""
			SELECT i.input_key, i.content_fingerprint FROM notice_input_selection_item i
			JOIN notice_input_selection s ON s.id = i.input_selection_id
			WHERE s.id = :sel AND s.opportunity_revision_id = :rev AND i.input_kind = 'DOCUMENT'
			""", new MapSqlParameterSource("sel", inputSelectionId).addValue("rev", revisionId), rs -> {
				selected.put(rs.getString("input_key"), rs.getString("content_fingerprint"));
			});
		return current.equals(selected);
	}

	private Result evaluate(UUID revisionId, List<Doc> docs) {
		if (docs.isEmpty()) {
			return new Result(Status.HELD, NO_DOCUMENTS, null, 0, Map.of());
		}
		Map<String, Integer> reasons = docs.stream().filter(d -> d.reason() != null)
			.collect(Collectors.toMap(Doc::reason, d -> 1, Integer::sum, LinkedHashMap::new));
		if (reasons.isEmpty()) {
			return new Result(Status.SELECTED, null, null, docs.size(), Map.of());
		}
		String first = REASON_ORDER.stream().filter(reasons::containsKey).findFirst()
			.orElseThrow(() -> new IllegalStateException("모르는 보류 사유: " + reasons.keySet()));
		return new Result(Status.HELD, first, null, docs.size(), reasons);
	}

	private List<Doc> documents(UUID revisionId) {
		return jdbc.query("SELECT d.id, " + DOCUMENT_REASON_SQL + " AS reason, p.parse_result_id, p.input_file_sha256 FROM "
				+ DOCUMENTS_FROM_SQL + " WHERE d.opportunity_revision_id = :rev AND d.document_status = 'ACTIVE' ORDER BY d.id",
			new MapSqlParameterSource("rev", revisionId), (rs, n) -> new Doc(rs.getObject("id", UUID.class),
				rs.getString("reason"), rs.getString("parse_result_id"), rs.getString("input_file_sha256")));
	}
}
