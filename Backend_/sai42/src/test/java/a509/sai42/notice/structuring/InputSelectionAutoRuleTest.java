package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.structuring.InputSelectionAutoRule.Result;
import a509.sai42.notice.structuring.InputSelectionAutoRule.Status;
import a509.sai42.notice.structuring.NoticeStructuringTargetQuery.Target;
import a509.sai42.notice.structuring.PostprocessRequest.Extraction;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * S1 입력 선택 자동 규칙과 보류 사유별 건수를 실제 DB로 확인한다(11-11 합의).
 */
@IntegrationTest
class InputSelectionAutoRuleTest {

	private static final Instant T = Instant.parse("2026-11-11T02:00:00Z");
	private static final String FILE = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";

	@Autowired
	InputSelectionAutoRule rule;

	@Autowired
	NoticeStructuringHoldQuery holds;

	@Autowired
	NoticeStructuringTargetQuery targets;

	@Autowired
	PostprocessRequestBuilder builder;

	@Autowired
	NoticeResultSetStore attempts;

	@Autowired
	NoticeParseResultStore parseStore;

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 살아_있는_문서_전체를_필수로_고정하고_같은_파싱이면_같은_S1을_다시_쓴다() {
		UUID revision = revision();
		String spec = parsedDocument(revision, "SPECIFICATION_ATTACHMENT", DocumentStatus.PARSED, "COMPLETE");
		String notice = parsedDocument(revision, "STANDARD_NOTICE", DocumentStatus.PARSED, "COMPLETE");
		// 지운 문서는 넣지 않는다
		UUID deleted = document(revision, "DOWNLOADED", "FAILED");
		jdbc.update("UPDATE document SET document_status = 'DELETED', deleted_at = now() WHERE id = ?", deleted);

		Result result = rule.select(revision);

		assertThat(result.status()).isEqualTo(Status.SELECTED);
		assertThat(result.documentCount()).isEqualTo(2);
		Map<String, Object> s1 = jdbc.queryForMap("""
			SELECT selection_policy_version, required_document_count, undetermined_count FROM notice_input_selection WHERE id = ?""",
			result.inputSelectionId());
		assertThat(s1).containsEntry("selection_policy_version", InputSelectionAutoRule.POLICY_VERSION)
			.containsEntry("required_document_count", 2).containsEntry("undetermined_count", 0);
		List<Map<String, Object>> items = jdbc.queryForList("""
			SELECT input_key, input_kind, content_fingerprint, requiredness, expected_areas_json::text AS areas
			FROM notice_input_selection_item WHERE input_selection_id = ? ORDER BY input_key""", result.inputSelectionId());
		assertThat(items).extracting(i -> i.get("input_key")).containsExactlyInAnyOrder("PARSE:" + spec, "PARSE:" + notice);
		assertThat(items).allSatisfy(i -> {
			assertThat(i).containsEntry("input_kind", "DOCUMENT").containsEntry("content_fingerprint", FILE)
				.containsEntry("requiredness", "REQUIRED");
			assertThat((String) i.get("areas")).contains("OVERVIEW", "ELIGIBILITY", "TASK", "EVALUATION", "BID_SUBMISSION");
		});
		// 같은 문서·같은 파싱 → 같은 S1
		assertThat(rule.select(revision).inputSelectionId()).isEqualTo(result.inputSelectionId());
		// 이 S1로 후처리 준비 요청을 만들 수 있다(문서 2건, 필수 영역 전체)
		PostprocessRequest request = builder.build(revision, result.inputSelectionId(), "attempt-s1",
			new Extraction("v4.2", "notice-structure-0.1", "seg-v2", "v4.2-s1-b8f2f9bc2ff7", "v4.2-s2-337526b1707d"));
		assertThat(request.sourceManifest().documents()).hasSize(2);
		assertThat(request.requestedInputs()).allSatisfy(i -> assertThat(i.requiredAreas()).containsExactlyElementsOf(PostprocessRequest.AREAS));
	}

	@Test
	void 문서가_없거나_하나라도_실패_미지원_부분_대기면_보류하고_오래_남는_사유를_먼저_보고한다() {
		UUID empty = revision();
		assertThat(rule.select(empty)).extracting(Result::status, Result::holdReason)
			.containsExactly(Status.HELD, InputSelectionAutoRule.NO_DOCUMENTS);

		UUID failed = revision();
		parsedDocument(failed, "SPECIFICATION_ATTACHMENT", DocumentStatus.PARSED, "COMPLETE");
		document(failed, "DOWNLOADED", "FAILED");
		document(failed, "PENDING", "NOT_STARTED");
		Result held = rule.select(failed);
		assertThat(held.status()).isEqualTo(Status.HELD);
		assertThat(held.holdReason()).isEqualTo("DOCUMENT_PARSE_FAILED");
		assertThat(held.inputSelectionId()).isNull();
		assertThat(held.documentReasons()).containsOnly(Map.entry("DOCUMENT_PARSE_FAILED", 1),
			Map.entry("DOCUMENT_DOWNLOAD_PENDING", 1));
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_input_selection WHERE opportunity_revision_id = ?",
			Integer.class, failed)).isZero();

		// 문서 상태는 SUCCEEDED지만 파싱 결과가 부분 처리
		UUID partial = revision();
		parsedDocument(partial, "SPECIFICATION_ATTACHMENT", DocumentStatus.PARTIAL, "PARTIAL");
		assertThat(rule.evaluate(partial).holdReason()).isEqualTo("DOCUMENT_PARSE_PARTIAL");

		UUID unsupported = revision();
		document(unsupported, "DOWNLOADED", "UNSUPPORTED_FORMAT");
		assertThat(rule.evaluate(unsupported).holdReason()).isEqualTo("DOCUMENT_UNSUPPORTED_FORMAT");

		UUID noParse = revision();
		document(noParse, "DOWNLOADED", "SUCCEEDED");
		assertThat(rule.evaluate(noParse).holdReason()).isEqualTo("DOCUMENT_NO_CURRENT_PARSE");

		// 문서를 다시 받아 해시가 바뀌었는데 현재 파싱은 옛 파일
		UUID staleParse = revision();
		parsedDocument(staleParse, "SPECIFICATION_ATTACHMENT", DocumentStatus.PARSED, "COMPLETE");
		jdbc.update("UPDATE document SET content_hash = ? WHERE opportunity_revision_id = ?", "f".repeat(64), staleParse);
		assertThat(rule.evaluate(staleParse).holdReason()).isEqualTo("DOCUMENT_PARSE_STALE");

		UUID running = revision();
		document(running, "DOWNLOADED", "RUNNING");
		assertThat(rule.evaluate(running).holdReason()).isEqualTo("DOCUMENT_PARSE_PENDING");

		// 실행기 대상 고르기도 같은 판정: 보류 버전은 고르지 않는다
		UUID ready = revision();
		parsedDocument(ready, "SPECIFICATION_ATTACHMENT", DocumentStatus.PARSED, "COMPLETE");
		List<UUID> picked = targets.next(10_000).stream().map(Target::revisionId).toList();
		assertThat(picked).contains(ready).doesNotContain(empty, failed, partial, unsupported, noParse, running);
	}

	@Test
	void 보류_사유별_건수를_버전마다_하나씩_센다() {
		Map<String, Integer> before = holds.counts();

		UUID noDocs = revision();
		UUID failed = revision();
		document(failed, "DOWNLOADED", "FAILED");
		UUID waiting = revision();
		parsedDocument(waiting, "SPECIFICATION_ATTACHMENT", DocumentStatus.PARSED, "COMPLETE");
		UUID running = revision();
		parsedDocument(running, "SPECIFICATION_ATTACHMENT", DocumentStatus.PARSED, "COMPLETE");
		attempts.startAttempt(running, "structuring/v2", List.of(), T);
		UUID lastFailed = revision();
		parsedDocument(lastFailed, "SPECIFICATION_ATTACHMENT", DocumentStatus.PARSED, "COMPLETE");
		var attempt = attempts.startAttempt(lastFailed, "structuring/v2", List.of(), T);
		attempts.finishAttempt(attempt.runId(), "FAILED", T, "CORE_TASKS_NOT_SELECTED", null);
		UUID exhausted = revision();
		parsedDocument(exhausted, "SPECIFICATION_ATTACHMENT", DocumentStatus.PARSED, "COMPLETE");
		for (int i = 0; i < 3; i++) {
			var a = attempts.startAttempt(exhausted, "structuring/v2", List.of(), T);
			attempts.finishAttempt(a.runId(), "FAILED", T, "TEST", null);
		}

		Map<String, Integer> diff = diff(before, holds.counts());

		assertThat(diff).containsOnly(Map.entry(InputSelectionAutoRule.NO_DOCUMENTS, 1),
			Map.entry("DOCUMENT_PARSE_FAILED", 1), Map.entry(NoticeStructuringHoldQuery.WAITING, 1),
			Map.entry(NoticeStructuringHoldQuery.RUNNING, 1),
			Map.entry(NoticeStructuringHoldQuery.ATTEMPT_FAILED_PREFIX + "CORE_TASKS_NOT_SELECTED", 1),
			Map.entry(NoticeStructuringHoldQuery.ATTEMPTS_EXHAUSTED, 1));
	}

	// ---- 도우미 ----

	private static Map<String, Integer> diff(Map<String, Integer> before, Map<String, Integer> after) {
		Map<String, Integer> diff = new HashMap<>();
		after.forEach((k, v) -> {
			int d = v - before.getOrDefault(k, 0);
			if (d != 0) {
				diff.put(k, d);
			}
		});
		return diff;
	}

	/** @return 현재 파싱 결과의 parse_result_id */
	private String parsedDocument(UUID revision, String role, DocumentStatus status, String coverage) {
		UUID document = document(revision, "DOWNLOADED", "NOT_STARTED");
		jdbc.update("UPDATE document SET document_role = ? WHERE id = ?", role, document);
		UUID run = recorder.start(revision, document, 1, FILE, "test-policy", T).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, T, T.plus(Duration.ofMinutes(1)))).isTrue();
		String prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
		parseStore.accept(run, parsed(prs, job, status, coverage), null);
		jdbc.update("UPDATE document SET extraction_status = 'SUCCEEDED' WHERE id = ?", document);
		return prs;
	}

	private UUID document(UUID revision, String downloadStatus, String extractionStatus) {
		UUID object = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class,
			                           storage_uri, mime_type)
			VALUES (?, ?, 'SHA-256', 2494, 'STORED', 'notice-attachment-v1', ?, 'application/pdf')
			""", object, FILE, "notice-attachments/2026/11/" + UUID.randomUUID() + ".pdf");
		UUID document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, stored_object_id,
			                      content_hash)
			VALUES (?, ?, ?, 'SPECIFICATION_ATTACHMENT', '제안요청서.pdf', 'https://www.g2b.go.kr/f',
			        '[]'::jsonb, ?, ?, 'ACTIVE', ?, ?)
			""", document, revision, "ntceSpecDocUrl" + UUID.randomUUID().toString().substring(0, 6), downloadStatus,
			extractionStatus, object, FILE);
		return document;
	}

	private VerifiedResult parsed(String prs, String job, DocumentStatus status, String coverage) {
		Map<String, Object> block = new LinkedHashMap<>();
		block.put("blockId", "b-0001");
		block.put("order", 1);
		block.put("kind", "TEXT");
		block.put("locationKind", "PDF_BLOCK");
		block.put("location", Map.of("page", 1, "block", 1));
		block.put("text", "입찰 참가자격");
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseResultId", prs);
		parsed.put("fileSha256", FILE);
		parsed.put("documentStatus", status.name());
		parsed.put("coverage", "COMPLETE".equals(coverage)
			? Map.of("state", coverage, "missingUnits", List.of(), "reasons", List.of())
			: Map.of("state", coverage, "missingUnits", List.of(Map.of("page", 2)), "reasons", List.of("OCR_REQUIRED")));
		parsed.put("blocks", List.of(block));
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", job);
		envelope.put("file", Map.of("sha256", FILE, "detectedFormat", "PDF"));
		envelope.put("parsedDocument", parsed);
		byte[] raw = jsonMapper.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		return new VerifiedResult(raw, prs, "a".repeat(64), status, coverage, "a".repeat(64), "pipe-1", "b".repeat(64));
	}

	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26S1" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', 'S1 규칙 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, Timestamp.from(T));
		// 실행기 전체 모드 대상 조건(서비스 범위 안 + 마감 전)
		StructuringTargetFixture.eligible(jdbc, id, Instant.now().plus(java.time.Duration.ofDays(30)));
		return id;
	}
}
