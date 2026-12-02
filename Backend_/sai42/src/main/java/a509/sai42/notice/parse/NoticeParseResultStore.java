package a509.sai42.notice.parse;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.integration.ai.parse.JsonCanonicalization;
import a509.sai42.integration.ai.parse.ParsedDocumentLocations.Parsed;
import a509.sai42.notice.parse.StoredBlocksHash.StoredBlock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 파싱 결과(P) 저장 — {@link ParseResultSink} 구현(DB-03 개정판 1부 4판, BE3 11-05 확인).
 *
 * <p>한 트랜잭션에서: ① 잠금(002 → 003 FOR SHARE → 006 → 015 FOR UPDATE) ② 앱 검증(소속·AI 작업 ID·입력 식별·블록 수·멱등)
 * ③ {@code fn_be2_store_parse_result}(P·본문·009 블록·연결표) ④ {@code fn_be2_apply_parse_selection}(현재 P 포인터·006 집계).
 * 쓰기는 모두 DB 함수가 하고(앱 직접 DML 없음), 커밋 시점에 DB가 블록 수·저장 블록 해시를 다시 계산해 대조한다.</p>
 *
 * <ul>
 *   <li><b>멱등</b>: 같은 parseResultId·결과 지문·문서·버전·AI 작업·015·입력 해시면 기존 P를 다시 쓴다(쓰기 없음). 그래서
 *       P 커밋 뒤 015 종료 전에 중단돼도 다음 폴링이 같은 결과를 받으면 실행기가 015를 SUCCEEDED로 닫는다(복구).</li>
 *   <li><b>충돌</b>: 같은 parseResultId(또는 AI 작업·015)인데 위 값 중 하나라도 다르면 {@link ParseResultConflictException}.
 *       아무것도 쓰지 않는다. 실행기는 015를 재시도 없이 FAILED로 닫는다.</li>
 *   <li><b>입력 식별</b>: 봉투 {@code file.sha256} = {@code parsedDocument.fileSha256} = 015 {@code file_hash} = 007
 *       {@code content_hash}. 다르면 {@link ParseInputMismatchException}(재시도해도 같은 결과라 FAILED).</li>
 * </ul>
 */
@Component
public class NoticeParseResultStore implements ParseResultSink {

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	public NoticeParseResultStore(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper, Clock clock) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	@Override
	@Transactional
	public void accept(UUID runId, VerifiedResult result, Parsed locations) {
		Objects.requireNonNull(runId, "runId");
		Objects.requireNonNull(result, "result");
		Run run = lock(runId);
		JsonNode envelope = jsonMapper.readTree(result.rawBody());
		JsonNode parsed = envelope.path("parsedDocument");
		String aiJobId = str(envelope.path("aiJobId"));
		String inputHash = str(envelope.path("file").path("sha256"));

		Optional<Existing> existing = findExisting(result.parseResultId(), aiJobId, runId);
		if (existing.isPresent()) {
			Existing p = existing.get();
			boolean same = p.parseResultId().equals(result.parseResultId())
				&& p.resultContentSha256().equals(result.resultContentSha256()) && p.documentId().equals(run.documentId())
				&& p.revisionId().equals(run.revisionId()) && p.aiJobId().equals(aiJobId) && p.runId().equals(runId)
				&& p.inputFileSha256().equals(inputHash);
			if (!same) {
				throw new ParseResultConflictException("같은 파싱 결과·AI 작업·시도에 다른 내용이 있습니다: " + result.parseResultId());
			}
			return; // 재수신(복구 포함): 쓰기 없음
		}

		if (!"PROCESSING".equals(run.status())) {
			throw new IllegalStateException("진행 중인 파싱 시도가 아닙니다: " + runId + " " + run.status());
		}
		if (aiJobId == null || !aiJobId.equals(run.aiJobId())) {
			throw new ParseInputMismatchException("AI 작업 ID가 파싱 시도와 다릅니다.");
		}
		if (inputHash == null || !inputHash.equals(str(parsed.path("fileSha256")))
			|| !inputHash.equals(run.fileHash()) || !inputHash.equals(run.objectHash())) {
			throw new ParseInputMismatchException("파싱 입력 파일 해시가 요청·저장 파일과 다릅니다.");
		}

		List<Map<String, Object>> blocks = new ArrayList<>();
		List<StoredBlock> stored = new ArrayList<>();
		List<Object> rawBlocks = new ArrayList<>();
		JsonNode blockNodes = parsed.path("blocks");
		for (int i = 0; i < blockNodes.size(); i++) {
			JsonNode node = blockNodes.get(i);
			rawBlocks.add(jsonMapper.convertValue(node, Object.class));
			String text = node.path("text").isString() ? node.path("text").stringValue() : null;
			String blockId = str(node.path("blockId"));
			String kind = str(node.path("kind"));
			JsonNode location = node.path("location");
			Map<String, Object> locationJson = new LinkedHashMap<>();
			locationJson.put("locationKind", str(node.path("locationKind")));
			locationJson.put("location", jsonMapper.convertValue(location, Object.class));
			Map<String, Object> block = new LinkedHashMap<>();
			block.put("span_id", IdGenerator.newId().toString());
			block.put("block_index", i);
			block.put("source_order", node.path("order").isIntegralNumber() ? node.path("order").intValue() : null);
			block.put("block_id", blockId);
			block.put("block_kind", kind);
			block.put("text", text);
			block.put("page_no", location.path("page").isIntegralNumber() ? location.path("page").intValue() : null);
			block.put("location_json", locationJson);
			blocks.add(block);
			if (text != null && !text.isBlank()) {
				stored.add(new StoredBlock(blockId, i, kind, text));
			}
		}
		JsonNode coverage = parsed.path("coverage");
		List<String> reasons = new ArrayList<>();
		coverage.path("reasons").forEach(r -> reasons.add(str(r.path("code"))));
		JsonNode ocr = parsed.path("extensions").path("parseApi").path("ocr");

		Map<String, Object> p = new LinkedHashMap<>();
		p.put("id", IdGenerator.newId().toString());
		p.put("parse_result_id", result.parseResultId());
		p.put("ai_job_id", aiJobId);
		p.put("document_area", "NOTICE");
		p.put("input_format", inputFormat(envelope.path("file")));
		p.put("input_file_sha256", inputHash);
		p.put("coverage_reason_codes", reasons);
		p.put("missing_unit_count", coverage.path("missingUnits").size());
		p.put("ocr_status", ocr.path("status").isString() ? ocr.path("status").stringValue() : null);
		p.put("ocr_reason", ocr.path("reason").isString() ? ocr.path("reason").stringValue() : null);
		p.put("document_status", result.documentStatus().name());
		p.put("coverage_state", result.coverageState());
		p.put("pipeline_version", result.pipelineVersion());
		p.put("parse_identity_sha256", result.parseIdentitySha256());
		p.put("result_content_sha256", result.resultContentSha256());
		p.put("response_body_sha256", StoredBlocksHash.sha256(result.rawBody()));
		p.put("block_count", blocks.size());
		p.put("blocks_sha256", result.blocksSha256() != null ? result.blocksSha256()
			: JsonCanonicalization.sha256Hex(rawBlocks));
		p.put("stored_blocks_sha256", StoredBlocksHash.compute(stored));
		p.put("received_at", clock.instant().toString());

		UUID parseId = jdbc.queryForObject("""
			SELECT fn_be2_store_parse_result(:run, CAST(:result AS jsonb), CAST(:blocks AS jsonb), :body)
			""", new MapSqlParameterSource().addValue("run", runId).addValue("result", jsonMapper.writeValueAsString(p))
			.addValue("blocks", jsonMapper.writeValueAsString(blocks))
			.addValue("body", new String(result.rawBody(), StandardCharsets.UTF_8)), UUID.class);
		jdbc.queryForObject("SELECT fn_be2_apply_parse_selection(:doc, :parse)",
			new MapSqlParameterSource().addValue("doc", run.documentId()).addValue("parse", parseId), String.class);
	}

	/**
	 * P 없이 끝난 파싱 시도(형식 미지원·실패)의 006 기록. 현재 P가 있으면 006을 바꾸지 않는다(2.6 전이표).
	 *
	 * @param outcome FAILED 또는 UNSUPPORTED_FORMAT
	 */
	@Override
	@Transactional
	public void recordOutcome(UUID runId, String outcome) {
		UUID documentId = jdbc.queryForObject("SELECT document_id FROM processing_run WHERE id = :id",
			new MapSqlParameterSource("id", runId), UUID.class);
		jdbc.queryForObject("SELECT fn_be2_record_parse_outcome(:doc, :run, :outcome)",
			new MapSqlParameterSource().addValue("doc", documentId).addValue("run", runId).addValue("outcome", outcome),
			Boolean.class);
	}

	/** 2.7.2 잠금 순서: 002·003 FOR SHARE → 006 → 015 FOR UPDATE. */
	private Run lock(UUID runId) {
		Map<String, Object> ids = jdbc.queryForMap("""
			SELECT r.document_id, r.opportunity_revision_id, v.opportunity_id
			FROM processing_run r JOIN opportunity_revision v ON v.id = r.opportunity_revision_id
			WHERE r.id = :id AND r.event_type = 'PROCESSING' AND r.document_id IS NOT NULL
			""", new MapSqlParameterSource("id", runId));
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", runId)
			.addValue("doc", ids.get("document_id")).addValue("rev", ids.get("opportunity_revision_id"))
			.addValue("opp", ids.get("opportunity_id"));
		jdbc.queryForList("SELECT id FROM opportunity WHERE id = :opp FOR SHARE", params);
		jdbc.queryForList("SELECT id FROM opportunity_revision WHERE id = :rev FOR SHARE", params);
		Map<String, Object> doc = jdbc.queryForMap("""
			SELECT o.content_hash AS object_hash FROM document d LEFT JOIN stored_object o ON o.id = d.stored_object_id
			WHERE d.id = :doc FOR UPDATE OF d
			""", params);
		Map<String, Object> run = jdbc.queryForMap("""
			SELECT run_status, ai_job_id, file_hash FROM processing_run WHERE id = :id FOR UPDATE
			""", params);
		return new Run((UUID) ids.get("document_id"), (UUID) ids.get("opportunity_revision_id"),
			(String) run.get("run_status"), (String) run.get("ai_job_id"), (String) run.get("file_hash"),
			(String) doc.get("object_hash"));
	}

	private Optional<Existing> findExisting(String parseResultId, String aiJobId, UUID runId) {
		return jdbc.query("""
			SELECT parse_result_id, result_content_sha256, document_id, opportunity_revision_id, ai_job_id,
			       processing_run_id, input_file_sha256
			FROM notice_document_parse_result
			WHERE parse_result_id = :prs OR ai_job_id = :job OR processing_run_id = :run
			ORDER BY (parse_result_id = :prs) DESC LIMIT 1
			""", new MapSqlParameterSource().addValue("prs", parseResultId).addValue("job", aiJobId).addValue("run", runId),
			(rs, i) -> new Existing(rs.getString("parse_result_id"), rs.getString("result_content_sha256"),
				rs.getObject("document_id", UUID.class), rs.getObject("opportunity_revision_id", UUID.class),
				rs.getString("ai_job_id"), rs.getObject("processing_run_id", UUID.class), rs.getString("input_file_sha256")))
			.stream().findFirst();
	}

	private static String inputFormat(JsonNode file) {
		String detected = file.path("detectedFormat").isString() ? file.path("detectedFormat").stringValue() : null;
		String declared = file.path("declaredFormat").isString() ? file.path("declaredFormat").stringValue() : null;
		String value = detected != null ? detected : declared;
		return value != null && List.of("PDF", "HWP", "HWPX", "DOCX", "PNG", "JPG", "JPEG").contains(value) ? value : "OTHER";
	}

	private record Run(UUID documentId, UUID revisionId, String status, String aiJobId, String fileHash,
					   String objectHash) {
	}

	private record Existing(String parseResultId, String resultContentSha256, UUID documentId, UUID revisionId,
							String aiJobId, UUID runId, String inputFileSha256) {
	}

	/** 같은 parseResultId·AI 작업·시도에 다른 내용 — 재시도해도 같은 충돌이라 015는 FAILED(재시도 불가). */
	public static class ParseResultConflictException extends RuntimeException {
		public ParseResultConflictException(String message) {
			super(message);
		}
	}

	private static String str(JsonNode node) {
		return node != null && node.isString() ? node.stringValue() : null;
	}

	/** 요청·저장 파일과 결과의 입력 식별·AI 작업 ID가 다름 — 015는 FAILED(재시도 불가). */
	public static class ParseInputMismatchException extends RuntimeException {
		public ParseInputMismatchException(String message) {
			super(message);
		}
	}
}
