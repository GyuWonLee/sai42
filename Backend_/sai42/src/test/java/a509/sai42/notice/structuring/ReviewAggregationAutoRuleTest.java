package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.structuring.NoticeResultSetStore.Area;
import a509.sai42.notice.structuring.NoticeResultSetStore.Input;
import a509.sai42.notice.structuring.NoticeResultSetStore.InputRef;
import a509.sai42.notice.structuring.NoticeResultSetStore.Outcome;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.notice.structuring.ReviewAggregationAutoRule.Result;
import a509.sai42.notice.structuring.ReviewAggregationAutoRule.Status;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * S2 검토 집계 자동 규칙을 실제 DB로 확인한다(11-11 합의).
 */
@IntegrationTest
class ReviewAggregationAutoRuleTest {

	private static final Instant T = Instant.parse("2026-11-11T03:00:00Z");
	private static final String FILE = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";

	@Autowired
	ReviewAggregationAutoRule rule;

	@Autowired
	InputSelectionAutoRule s1Rule;

	@Autowired
	NoticeResultSetStore store;

	@Autowired
	NoticeParseResultStore parseStore;

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate namedJdbc;

	@Autowired
	NoticeAdoptionService adoptionService;

	@Test
	void 배점_미확인_스위치를_켜면_항목은_있고_배점만_못_읽은_평가_영역을_채택하고_증명에_남긴다() {
		ReviewAggregationAutoRule unconfirmed = new ReviewAggregationAutoRule(namedJdbc, adoptionService, jsonMapper, true);
		List<Area> areas = List.of(new Area("TASK", "SUCCEEDED", 2), new Area("ELIGIBILITY", "SUCCEEDED", 1),
			new Area("EVALUATION", "SUCCEEDED", 3));
		Map<String, List<String>> pointsOnly = Map.of("EVALUATION",
			List.of(ReviewAggregationAutoRule.EVALUATION_POINTS_UNPARSED));

		// 스위치 꺼짐(기본): 지금처럼 평가 영역을 막는다
		Fixture off = fixture(1);
		storeItems(off, "PROCESSED", true, areas);
		store.seal(off.set(), "c-" + off.set(), ResultSetSealHash.SCHEMA);
		assertThat(rule.aggregate(off.revision(), off.s1(), off.set(), pointsOnly).notAdopted())
			.containsEntry("EVALUATION", ReviewAggregationAutoRule.EVALUATION_POINTS_UNPARSED);

		// 켜짐: 배점 사유뿐이면 채택하고, 증명에 배점 미확인과 원래 사유를 남긴다
		Fixture on = fixture(1);
		storeItems(on, "PROCESSED", true, areas);
		store.seal(on.set(), "c-" + on.set(), ResultSetSealHash.SCHEMA);
		Result adopted = unconfirmed.aggregate(on.revision(), on.s1(), on.set(), pointsOnly);
		assertThat(adopted.adoptedAreas()).containsExactly("ELIGIBILITY", "EVALUATION", "TASK");
		Map<String, Object> proof = jdbc.queryForMap("""
			SELECT proof_json->>'evaluationPointsUnconfirmed' AS unconfirmed, proof_json->'areaBlocks'->>'EVALUATION' AS blocks
			FROM notice_review_proof WHERE review_snapshot_id = ? AND proof_kind = 'REQUIRED_INPUTS_COMPLETE'""",
			adopted.reviewSnapshotId());
		assertThat(proof).containsEntry("unconfirmed", "true")
			.containsEntry("blocks", "[\"" + ReviewAggregationAutoRule.EVALUATION_POINTS_UNPARSED + "\"]");

		// 켜져 있어도 다른 차단 사유가 함께 있거나 항목이 없으면 막는다
		Fixture mixed = fixture(1);
		storeItems(mixed, "PROCESSED", true, areas);
		store.seal(mixed.set(), "c-" + mixed.set(), ResultSetSealHash.SCHEMA);
		assertThat(unconfirmed.aggregate(mixed.revision(), mixed.s1(), mixed.set(), Map.of("EVALUATION",
			List.of("INPUT_NOT_READY", ReviewAggregationAutoRule.EVALUATION_POINTS_UNPARSED))).notAdopted())
			.containsKey("EVALUATION");
		Fixture empty = fixture(1);
		storeItems(empty, "PROCESSED", true, List.of(new Area("TASK", "SUCCEEDED", 2),
			new Area("ELIGIBILITY", "SUCCEEDED", 1), new Area("EVALUATION", "SUCCEEDED", 0)));
		store.seal(empty.set(), "c-" + empty.set(), ResultSetSealHash.SCHEMA);
		assertThat(unconfirmed.aggregate(empty.revision(), empty.s1(), empty.set(), pointsOnly).notAdopted())
			.containsEntry("EVALUATION", ReviewAggregationAutoRule.EMPTY_RESULT);
	}

	/** 시도 하나: S1 → 시도(manifest = S1) → R(열림). */
	private record Fixture(UUID revision, UUID s1, UUID run, UUID set, List<String> keys, List<UUID> documents) {
	}

	@Test
	void 같은_시도의_S1_P_R이_맞으면_정상_처리되고_차단_없는_영역만_모든_입력에_채택한다() {
		Fixture f = fixture(2);
		storeItems(f, "PROCESSED", true, List.of(new Area("TASK", "SUCCEEDED", 2), new Area("ELIGIBILITY", "SUCCEEDED", 1),
			new Area("EVALUATION", "NOT_FOUND_IN_PROCESSED_INPUT", 0), new Area("BID_SUBMISSION", "PARTIAL", null),
			new Area("OVERVIEW", "SUCCEEDED", 1), new Area("DELIVERABLE", "SUCCEEDED", 0),
			new Area("SUBMISSION", "NOT_REQUESTED", null), new Area("EXTRA", "SOMETHING_NEW", 3)));
		store.seal(f.set(), "c-" + f.set(), ResultSetSealHash.SCHEMA);

		Result result = rule.aggregate(f.revision(), f.s1(), f.set(), Map.of("OVERVIEW", List.of("REVIEW_REQUIRED")));

		assertThat(result.status()).isEqualTo(Status.ADOPTED);
		assertThat(result.adoptedAreas()).containsExactly("ELIGIBILITY", "EVALUATION", "TASK");
		// 명시적 정상 0건(NOT_FOUND·항목 0)은 채택한다(11-11 결정). SUCCEEDED인데 0건·NOT_REQUESTED·모르는 상태는 채택하지 않는다
		assertThat(result.notAdopted()).containsOnly(Map.entry("BID_SUBMISSION", "PARTIAL"),
			Map.entry("OVERVIEW", "REVIEW_REQUIRED"),
			Map.entry("DELIVERABLE", ReviewAggregationAutoRule.EMPTY_RESULT), Map.entry("SUBMISSION", "NOT_REQUESTED"),
			Map.entry("EXTRA", "SOMETHING_NEW"));
		Map<String, Object> s2 = jdbc.queryForMap("""
			SELECT aggregation_policy_version, eligibility_area_complete, mandatory_root_rule_count, input_selection_id
			FROM notice_review_snapshot WHERE id = ?""", result.reviewSnapshotId());
		assertThat(s2).containsEntry("aggregation_policy_version", ReviewAggregationAutoRule.POLICY_VERSION)
			.containsEntry("eligibility_area_complete", true).containsEntry("mandatory_root_rule_count", 0)
			.containsEntry("input_selection_id", f.s1());
		assertThat(jdbc.queryForList("""
			SELECT input_key || ':' || area FROM notice_review_area_adoption WHERE review_snapshot_id = ? ORDER BY 1""",
			String.class, result.reviewSnapshotId())).containsExactly(f.keys().get(0) + ":ELIGIBILITY",
			f.keys().get(0) + ":EVALUATION", f.keys().get(0) + ":TASK", f.keys().get(1) + ":ELIGIBILITY",
			f.keys().get(1) + ":EVALUATION", f.keys().get(1) + ":TASK");
		assertThat(jdbc.queryForObject("""
			SELECT proof_json->>'rule' FROM notice_review_proof WHERE review_snapshot_id = ? AND proof_kind = 'REQUIRED_INPUTS_COMPLETE'""",
			String.class, result.reviewSnapshotId())).isEqualTo(ReviewAggregationAutoRule.POLICY_VERSION);
		// 같은 내용이면 같은 S2
		assertThat(rule.aggregate(f.revision(), f.s1(), f.set(), Map.of("OVERVIEW", List.of("REVIEW_REQUIRED")))
			.reviewSnapshotId()).isEqualTo(result.reviewSnapshotId());
	}

	@Test
	void 봉인_전이거나_필수_입력이_부분_처리거나_시도_입력이_다르거나_P가_바뀌었거나_채택할_영역이_없으면_보류한다() {
		Fixture open = fixture(1);
		storeItems(open, "PROCESSED", true, List.of(new Area("TASK", "SUCCEEDED", 1)));
		assertThat(rule.aggregate(open.revision(), open.s1(), open.set(), Map.of()).holdReason())
			.isEqualTo(ReviewAggregationAutoRule.RESULT_SET_NOT_SEALED);

		Fixture partial = fixture(1);
		storeItems(partial, "PARTIAL", false, List.of(new Area("TASK", "SUCCEEDED", 1)));
		store.seal(partial.set(), "c-" + partial.set(), ResultSetSealHash.SCHEMA);
		assertThat(rule.aggregate(partial.revision(), partial.s1(), partial.set(), Map.of()).holdReason())
			.isEqualTo(ReviewAggregationAutoRule.REQUIRED_INPUT_NOT_PROCESSED);

		Fixture none = fixture(1);
		storeItems(none, "PROCESSED", true, List.of(new Area("TASK", "FAILED", null),
			new Area("EVALUATION", "NOT_FOUND_IN_PROCESSED_INPUT", null)));
		store.seal(none.set(), "c-" + none.set(), ResultSetSealHash.SCHEMA);
		Result held = rule.aggregate(none.revision(), none.s1(), none.set(), Map.of());
		assertThat(held.holdReason()).isEqualTo(ReviewAggregationAutoRule.NO_AREA_ADOPTED);
		assertThat(held.reviewSnapshotId()).isNull();
		// NOT_FOUND인데 항목 수 미상은 명시적 정상 0건이 아니다
		assertThat(held.notAdopted()).containsEntry("EVALUATION", ReviewAggregationAutoRule.NOT_FOUND_COUNT_INVALID);

		// 시도 manifest가 S1과 다름(다른 S1로 시작한 시도)
		Fixture other = fixture(1);
		jdbc.update("""
			UPDATE processing_run SET input_refs_json = '[{"type":"NOTICE_INPUT","input_key":"PARSE:other","content_fingerprint":"x"}]'::jsonb
			WHERE id = ?""", other.run());
		storeItems(other, "PROCESSED", true, List.of(new Area("TASK", "SUCCEEDED", 1)));
		store.seal(other.set(), "c-" + other.set(), ResultSetSealHash.SCHEMA);
		assertThat(rule.aggregate(other.revision(), other.s1(), other.set(), Map.of()).holdReason())
			.isEqualTo(ReviewAggregationAutoRule.ATTEMPT_MISMATCH);

		// R을 만든 뒤 문서가 다시 파싱돼 현재 P가 바뀜
		Fixture stale = fixture(1);
		storeItems(stale, "PROCESSED", true, List.of(new Area("TASK", "SUCCEEDED", 1)));
		store.seal(stale.set(), "c-" + stale.set(), ResultSetSealHash.SCHEMA);
		parse(stale.revision(), stale.documents().getFirst(), 2);
		assertThat(rule.aggregate(stale.revision(), stale.s1(), stale.set(), Map.of()).holdReason())
			.isEqualTo(ReviewAggregationAutoRule.PARSE_NOT_CURRENT);

		// AI가 다 처리했다고 해도 처리 범위가 S1 기준과 다르면 보류(필수 영역 일부만 덮음 / 지문 다름 / 범위 없음)
		for (Map<String, Object> scope : List.<Map<String, Object>>of(Map.of("requiredAreas", List.of("O", "E", "T")),
			Map.of("contentFingerprint", "0".repeat(64)), Map.of())) {
			Fixture narrow = fixture(1);
			Map<String, Object> processed = new LinkedHashMap<>(scope(narrow.keys().getFirst()));
			processed.putAll(scope);
			if (scope.isEmpty()) {
				processed.clear();
			}
			store.storeItems(narrow.set(), List.of(new Outcome(narrow.keys().getFirst(), "PROCESSED", true, processed)),
				List.of(new Area("TASK", "SUCCEEDED", 1)), List.of());
			store.seal(narrow.set(), "c-" + narrow.set(), ResultSetSealHash.SCHEMA);
			assertThat(rule.aggregate(narrow.revision(), narrow.s1(), narrow.set(), Map.of()).holdReason())
				.as("범위 %s", scope).isEqualTo(ReviewAggregationAutoRule.REQUIRED_INPUT_SCOPE_MISMATCH);
		}
	}

	@Test
	void FINAL_응답의_영역_검증_신호를_차단_사유로_뽑는다() throws Exception {
		JsonNode response;
		try (InputStream in = Objects.requireNonNull(getClass()
			.getResourceAsStream("/contracts/ai-structuring-v2/normal/03.response.json"))) {
			response = jsonMapper.readTree(in);
		}
		assertThat(ReviewAggregationAutoRule.areaBlocks(response)).isEmpty();

		ObjectNode areas = (ObjectNode) response.get("areas");
		// 차단 사유가 아닌 신호(정상 표본에도 있음): reviewRequired, noOmissionConfirmed=false
		((ObjectNode) areas.get("TASK")).put("reviewRequired", true);
		((ObjectNode) areas.get("TASK").get("completeness")).put("noOmissionConfirmed", false);
		// 영역 신호
		((ObjectNode) areas.get("EVALUATION").get("inputReadiness")).put("status", "MISSING_REQUIRED_INPUT");
		((ObjectNode) areas.get("ELIGIBILITY")).putArray("possibleOmissions").add("p3");
		((ObjectNode) areas.get("BID_SUBMISSION").get("completeness")).put("omissionHintCheck", "NOT_EXECUTED");
		((ObjectNode) areas.get("DELIVERABLE")).remove("possibleOmissions");
		// 파생 결과: 배점 일부 미파싱, 요약 실패
		((ObjectNode) response.get("derivedStatuses").get("EVALUATION_POINTS")).putArray("unparsedRanges").add("V-3");
		((ObjectNode) response.get("derivedStatuses").get("SUMMARY")).put("status", "FAILED");
		assertThat(ReviewAggregationAutoRule.areaBlocks(response)).containsOnly(
			Map.entry("EVALUATION", List.of("INPUT_NOT_READY", "EVALUATION_POINTS_UNPARSED")),
			Map.entry("ELIGIBILITY", List.of("POSSIBLE_OMISSIONS")),
			Map.entry("BID_SUBMISSION", List.of("CHECK_NOT_EXECUTED")),
			Map.entry("DELIVERABLE", List.of("FIELD_INVALID:possibleOmissions")),
			Map.entry("OVERVIEW", List.of("DERIVED_FAILED")));

		// 응답 전체 신호: 구조 무효·배정 안 된 검증 오류는 모든 영역을 막는다
		((ObjectNode) response.get("validity")).put("status", "HAS_INVALID_PARTS");
		((ObjectNode) response).putArray("unassignedValidationErrors").add("E-1");
		assertThat(ReviewAggregationAutoRule.areaBlocks(response).get("TASK"))
			.containsExactly("STRUCTURE_INVALID", "UNASSIGNED_VALIDATION_ERRORS");
		assertThat(ReviewAggregationAutoRule.areaBlocks(response)).containsKeys("OVERVIEW", "ELIGIBILITY", "TASK",
			"EVALUATION", "BID_SUBMISSION", "DELIVERABLE");
	}

	@Test
	void 파생_상태가_허용값_밖이거나_배점_PARTIAL이면_그_영역을_막는다() throws Exception {
		JsonNode response;
		try (InputStream in = Objects.requireNonNull(getClass()
			.getResourceAsStream("/contracts/ai-structuring-v2/normal/03.response.json"))) {
			response = jsonMapper.readTree(in);
		}
		ObjectNode derived = (ObjectNode) response.get("derivedStatuses");
		// 자격 트리에 배점 상태값, 요약에 모르는 값 — AI validity가 정상이어도 BE가 직접 막는다
		((ObjectNode) derived.get("ELIGIBILITY_TREE")).put("status", "PARSED");
		((ObjectNode) derived.get("SUMMARY")).put("status", "APPROVED");
		((ObjectNode) derived.get("EVALUATION_POINTS")).put("status", "PARTIAL");
		assertThat(ReviewAggregationAutoRule.areaBlocks(response)).containsOnly(
			Map.entry("ELIGIBILITY", List.of("DERIVED_STATUS_UNSUPPORTED")),
			Map.entry("OVERVIEW", List.of("DERIVED_STATUS_UNSUPPORTED")),
			Map.entry("EVALUATION", List.of("DERIVED_PARTIAL")));

		// 허용값 안의 비차단 상태(NOT_GENERATED·NOT_FOUND_IN_DOCUMENT)는 여기서 막지 않는다(항목 0건은 영역 채택 조건이 따로 막음)
		((ObjectNode) derived.get("ELIGIBILITY_TREE")).put("status", "NOT_FOUND_IN_DOCUMENT");
		((ObjectNode) derived.get("SUMMARY")).put("status", "NOT_GENERATED");
		((ObjectNode) derived.get("EVALUATION_POINTS")).put("status", "PARSED");
		assertThat(ReviewAggregationAutoRule.areaBlocks(response)).isEmpty();
	}

	// ---- 도우미 ----

	private Fixture fixture(int documents) {
		UUID revision = revision();
		List<UUID> docs = new java.util.ArrayList<>();
		for (int i = 0; i < documents; i++) {
			UUID doc = document(revision);
			parse(revision, doc, 1);
			docs.add(doc);
		}
		var s1 = s1Rule.select(revision);
		assertThat(s1.selected()).isTrue();
		List<Map<String, Object>> items = jdbc.queryForList("""
			SELECT input_key, content_fingerprint FROM notice_input_selection_item WHERE input_selection_id = ? ORDER BY input_key""",
			s1.inputSelectionId());
		List<InputRef> manifest = items.stream()
			.map(i -> new InputRef((String) i.get("input_key"), (String) i.get("content_fingerprint"))).toList();
		var attempt = store.startAttempt(revision, "structuring/v2", manifest, T);
		assertThat(store.markProcessing(attempt.runId(), "job-" + attempt.runId(), T)).isTrue();
		List<Input> inputs = items.stream().map(i -> {
			String key = (String) i.get("input_key");
			Map<String, Object> row = jdbc.queryForMap("SELECT id, document_id FROM notice_document_parse_result WHERE parse_result_id = ?",
				key.substring("PARSE:".length()));
			return new Input(key, "DOCUMENT", (UUID) row.get("document_id"), (UUID) row.get("id"), null, FILE, Map.of());
		}).toList();
		UUID set = store.open(revision, attempt.runId(), new SetSpec("AI_STRUCTURING", "ai-1", "postprocess/v2",
			Map.of("pipeline", "p1"), "res-" + attempt.runId(), "a".repeat(64)), inputs);
		return new Fixture(revision, s1.inputSelectionId(), attempt.runId(), set,
			items.stream().map(i -> (String) i.get("input_key")).toList(), docs);
	}

	private void storeItems(Fixture f, String outcome, boolean complete, List<Area> areas) {
		store.storeItems(f.set(), f.keys().stream().map(k -> new Outcome(k, outcome, complete, scope(k))).toList(), areas,
			List.of());
	}

	/** S1 기준과 같은 처리 범위(AI processedScope 모양). */
	private static Map<String, Object> scope(String inputKey) {
		Map<String, Object> scope = new LinkedHashMap<>();
		scope.put("scopeVersion", PostprocessRequest.SCOPE_VERSION);
		scope.put("parseResultId", inputKey.substring("PARSE:".length()));
		scope.put("contentFingerprint", FILE);
		scope.put("requiredAreas", PostprocessRequest.AREAS);
		return scope;
	}

	private void parse(UUID revision, UUID document, int generation) {
		UUID run = recorder.start(revision, document, generation, FILE, "test-policy", T.plusSeconds(generation)).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, T.plusSeconds(generation), T.plus(Duration.ofMinutes(5)))).isTrue();
		String prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
		parseStore.accept(run, parsed(prs, job), null);
		jdbc.update("UPDATE document SET extraction_status = 'SUCCEEDED' WHERE id = ?", document);
	}

	private UUID document(UUID revision) {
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
			        '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE', ?, ?)
			""", document, revision, "ntceSpecDocUrl" + UUID.randomUUID().toString().substring(0, 6), object, FILE);
		return document;
	}

	private VerifiedResult parsed(String prs, String job) {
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
		parsed.put("documentStatus", "PARSED");
		parsed.put("coverage", Map.of("state", "COMPLETE", "missingUnits", List.of(), "reasons", List.of()));
		parsed.put("blocks", List.of(block));
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", job);
		envelope.put("file", Map.of("sha256", FILE, "detectedFormat", "PDF"));
		envelope.put("parsedDocument", parsed);
		byte[] raw = jsonMapper.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		return new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARSED, "COMPLETE", "a".repeat(64), "pipe-1",
			"b".repeat(64));
	}

	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26S2" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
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
			VALUES (?, ?, 1, '000', 'S2 규칙 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, Timestamp.from(T));
		return id;
	}
}
