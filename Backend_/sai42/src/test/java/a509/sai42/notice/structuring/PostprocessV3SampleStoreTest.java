package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.structuring.NoticeResultSetStore.InputRef;
import a509.sai42.support.IntegrationTest;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI v3 전달 표본 FINAL을 실제 DB에 R로 저장·근거 연결·봉인(notice-result-set-seal/v3)한다. 표본 요청의 블록으로 두 문서(SYNA·SYNB)를
 * 파싱 저장하고, 공고·문서·P ID를 그 값으로 바꾼 뒤 AI처럼 지문·resultId를 다시 계산한 응답으로 확인한다. 실제 AI·GMS 호출 없음.
 */
@IntegrationTest
class PostprocessV3SampleStoreTest {

	private static final Instant T = Instant.parse("2026-11-12T01:00:00Z");
	private static final String BASE = "/contracts/ai-structuring-v3/cases/";

	@Autowired
	PostprocessResultStore resultStore;

	@Autowired
	PostprocessResponseValidator validator;

	@Autowired
	NoticeResultSetStore setStore;

	@Autowired
	NoticeParseResultStore parseStore;

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper json;

	@Autowired
	NoticeAdoptionService adoption;

	@Autowired
	a509.sai42.analysis.input.NoticeFixedInputSource fixedInputPort;

	@Autowired
	a509.sai42.notice.fixedinput.NoticeRuleTargetService ruleTargets;

	@Autowired
	a509.sai42.analysis.api.AnalysisNoticeSource analysisNotices;

	private UUID revision;
	private final Map<String, UUID> documents = new LinkedHashMap<>();
	private final Map<String, String> parses = new LinkedHashMap<>();
	private final Map<String, String> files = new LinkedHashMap<>();

	@BeforeEach
	void setUp() {
		revision = revision();
	}

	@ParameterizedTest
	@CsvSource({
		"joint-normal, AI_DRAFT, CONDITIONAL",
		"joint-other-explicit, AI_DRAFT, OTHER",
		"money-coefficient, AI_DRAFT, CONDITIONAL",
		"size-unsupported, AI_DRAFT, ",
		"summary-newline, AI_DRAFT, CONDITIONAL",
		"summary-blank, INVALID, CONDITIONAL",
		"summary-too-long, INVALID, CONDITIONAL",
		"joint-missing, AI_DRAFT, ",
		"common-invalid-value-not-in-source, AI_DRAFT, ",
		// AI 11-12 AND 복합 합성 표본(실적 5억 AND ISMS 인증), v5와 운영 기본 v5.1
		"and-performance-cert, AI_DRAFT, CONDITIONAL",
		"and-performance-cert-v5.1, AI_DRAFT, CONDITIONAL"})
	void v3_FINAL을_R로_저장하고_요약과_공동실적_조건까지_v3로_봉인한다(String name, String summaryStatus, String joint) {
		String dir = name + "/03-final/";
		Map<String, Object> rawRequest = json.readValue(resource(dir + "request.json"), MAP);
		prepareDocuments(rawRequest);
		PostprocessRequest request = json.convertValue(json.readValue(rewrite(resource(dir + "request.json")), MAP),
			PostprocessRequest.class);
		Map<String, Object> response = json.readValue(rewrite(resource(dir + "response.json")), MAP);
		response.put("resultId", PostprocessResponseValidator.resultId(response).toString());
		response.put("resultContentSha256", PostprocessResponseValidator.contentSha256(response));
		var validated = validator.validate(request, json.valueToTree(response));
		UUID attempt = attempt();

		var stored = resultStore.store(revision, attempt, request, validated);

		assertThat(stored.reused()).isFalse();
		assertThat(stored.evidence().failures()).as(name).isEmpty();
		assertThat(jdbc.queryForMap("SELECT set_status, seal_schema_version, processor_version FROM notice_result_set WHERE id = ?",
			stored.resultSetId()))
			.containsEntry("set_status", "SEALED").containsEntry("seal_schema_version", "notice-result-set-seal/v3")
			// 프로필 v5 또는 운영 기본 v5.1(AI 11-12 AND 표본)
			.hasEntrySatisfying("processor_version", v -> assertThat((String) v).satisfiesAnyOf(
				p -> assertThat(p).startsWith("v5|notice-structure-0.2|seg-v2|"),
				p -> assertThat(p).startsWith("v5.1|notice-structure-0.2|seg-v2|")));
		Map<String, Object> summary = jdbc.queryForMap(
			"SELECT summary_status, summary_text FROM notice_result_summary WHERE result_set_id = ?", stored.resultSetId());
		assertThat(summary).containsEntry("summary_status", summaryStatus);
		JsonNode sent = json.valueToTree(response).path("summary");
		if ("AI_DRAFT".equals(summaryStatus)) {
			// 원문(개행 포함)을 앞뒤 공백만 잘라 그대로 저장한다
			assertThat(summary.get("summary_text")).isEqualTo(sent.path("text").asString().strip());
		} else {
			assertThat(summary.get("summary_text")).isNull();
		}

		List<String> comparisons = jdbc.queryForList("""
			SELECT predicate_json -> 'comparison' ->> 'jointPerformance'
			FROM eligibility_rule WHERE result_set_id = ? AND predicate_json -> 'comparison' ->> 'subject' = 'PERFORMANCE'
			""", String.class, stored.resultSetId());
		if (joint == null) {
			assertThat(comparisons).isEmpty();
		} else {
			assertThat(comparisons).containsExactly(joint);
		}
		if ("CONDITIONAL".equals(joint)) {
			JsonNode condition = json.readTree(jdbc.queryForObject("""
				SELECT (predicate_json -> 'comparison' -> 'jointPerformanceCondition')::text FROM eligibility_rule
				WHERE result_set_id = ? AND predicate_json -> 'comparison' ->> 'subject' = 'PERFORMANCE'
				""", String.class, stored.resultSetId()));
			assertThat(condition.path("text").asString()).isNotBlank();
			assertThat(condition.path("evidenceKeys").isArray()).isTrue();
		}

		if (name.startsWith("and-performance-cert")) {
			// AND 부모 1 + 조건 잎 2: 실적 5억 원 이상(KRW·GTE), ISMS 인증 보유(EXISTS·targetCode). 잎은 AND 부모 아래
			Map<String, Object> root = jdbc.queryForMap("""
				SELECT id, logical_operator::text AS op FROM eligibility_rule
				WHERE result_set_id = ? AND rule_kind::text = 'LOGICAL' AND parent_rule_id IS NULL
				""", stored.resultSetId());
			assertThat(root).containsEntry("op", "AND");
			List<Map<String, Object>> leaves = jdbc.queryForList("""
				SELECT predicate_json -> 'comparison' ->> 'subject' AS subject, predicate_json -> 'comparison' ->> 'operator' AS op,
				       predicate_json -> 'comparison' ->> 'unit' AS unit, predicate_json -> 'comparison' ->> 'targetCode' AS code,
				       required_value_json::text AS required
				FROM eligibility_rule WHERE result_set_id = ? AND parent_rule_id = ? ORDER BY rule_order
				""", stored.resultSetId(), root.get("id"));
			assertThat(leaves).hasSize(2);
			assertThat(leaves).anySatisfy(l -> {
				assertThat(l).containsEntry("subject", "PERFORMANCE").containsEntry("op", "GTE").containsEntry("unit", "KRW");
				assertThat((String) l.get("required")).contains("500000000");
			});
			assertThat(leaves).anySatisfy(l ->
				assertThat(l).containsEntry("subject", "CERTIFICATION").containsEntry("op", "EXISTS").containsEntry("code", "ISMS"));
		}

		// 같은 응답 재수신은 같은 R
		var again = resultStore.store(revision, attempt, request, validated);
		assertThat(again.reused()).isTrue();
		assertThat(again.sealHash()).isEqualTo(stored.sealHash());
	}

	/**
	 * BE3 종단 시험용 v3 채택 표본(BE3 11-12 요청, 11-09 3_ready_with_evidence.json 대체). AI v3 FINAL(공동실적 CONDITIONAL)을 실제 DB에
	 * 저장·근거 연결·봉인(v3)하고 S1~S4 → 채택까지 이은 뒤, BE3가 받는 고정 입력 포트 값(FixedInput)을 JSON으로 남긴다.
	 * 파일: build/contract-samples/{표본 이름}(시험마다 새 id로 다시 만든다). 저장소에는 한 번 만든 것을 커밋해 둔다.
	 * 사례: 공동실적 CONDITIONAL(4), 인증 ISMS(5), 규모 SMALL(6) — BE3 11-12 인증·규모 표본 요청. 인증·규모는 ruleTargets 대상 코드도 확인
	 */
	@ParameterizedTest
	@CsvSource({
		"joint-normal, 4_v3_ready_with_evidence.json, PERFORMANCE, ",
		"cert-ISMS, 5_v3_certification_ready.json, CERTIFICATION, ISMS",
		"size-SMALL, 6_v3_company_size_ready.json, COMPANY_SIZE, SMALL",
		// 자격 묶음 AND(실적 5억 AND ISMS 인증, AI 11-12 합성 표본 v5.1)
		"and-performance-cert-v5.1, 7_v3_and_performance_certification_ready.json, CERTIFICATION, ISMS"})
	void BE3_종단_시험용_v3_채택_고정_입력_포트_표본을_만든다(String caseName, String fileName, String subject, String targetCode)
		throws Exception {
		String dir = caseName + "/03-final/";
		Instant published = Instant.parse("2026-11-10T00:00:00Z");
		Instant bidClose = Instant.parse("2026-12-01T01:00:00Z");
		jdbc.update("UPDATE opportunity_revision SET notice_published_at = ? WHERE id = ?", Timestamp.from(published), revision);
		jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    ends_at, timezone_name, is_required, requirement_policy_version, source_field, canonical_path,
			    schedule_raw, interpretation_status)
			VALUES (?, ?, 'schedule/BID_CLOSE', 'bidClseDt', 'APPLICATION', ?, 'Asia/Seoul', true, 'notice-deadline/v1',
			        '/bidClseDt', '/schedule/BID_CLOSE', '2026-12-01 10:00:00', 'SUCCEEDED')
			""", IdGenerator.newId(), revision, Timestamp.from(bidClose));
		Map<String, Object> rawRequest = json.readValue(resource(dir + "request.json"), MAP);
		prepareDocuments(rawRequest);
		PostprocessRequest request = json.convertValue(json.readValue(rewrite(resource(dir + "request.json")), MAP),
			PostprocessRequest.class);
		Map<String, Object> response = json.readValue(rewrite(resource(dir + "response.json")), MAP);
		response.put("resultId", PostprocessResponseValidator.resultId(response).toString());
		response.put("resultContentSha256", PostprocessResponseValidator.contentSha256(response));
		var validated = validator.validate(request, json.valueToTree(response));
		UUID set = resultStore.store(revision, attempt(), request, validated).resultSetId();

		// S1 → S2(모든 입력이 이 R) → S3(TASK 요구사항을 핵심 과업으로) → S4 균등 가중치 → 채택
		java.util.List<String> areas = jdbc.queryForList(
			"SELECT area FROM notice_result_set_area WHERE result_set_id = ? ORDER BY area", String.class, set);
		java.util.List<NoticeAdoptionService.InputItem> items = new ArrayList<>();
		java.util.List<NoticeAdoptionService.InputAdoption> adoptions = new ArrayList<>();
		parses.forEach((sample, prs) -> {
			String label = documents.keySet().stream().filter(sample::contains).findFirst().orElseThrow();
			items.add(new NoticeAdoptionService.InputItem("PARSE:" + prs, "DOCUMENT", files.get(label), "REQUIRED", areas, null, null));
			adoptions.add(new NoticeAdoptionService.InputAdoption("PARSE:" + prs, set, areas));
		});
		UUID s1 = adoption.inputSelection(revision, "input-select-auto/v1", items.size(), items);
		UUID s2 = adoption.reviewSnapshot(revision, s1, "review-auto/v2", true, null, adoptions,
			java.util.List.of(new NoticeAdoptionService.Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", items.size()))),
			Map.of());
		java.util.List<NoticeAdoptionService.TaskItem> tasks = new ArrayList<>();
		int[] n = {0};
		jdbc.queryForList("SELECT id, requirement_type FROM requirement WHERE result_set_id = ? ORDER BY requirement_order", set)
			.forEach(r -> {
				tasks.add(new NoticeAdoptionService.TaskItem((UUID) r.get("id"), set, "ADOPTED", "core-" + (++n[0]), null, null,
					java.util.List.of()));
			});
		assertThat(n[0]).as("표본에 과업이 있어야 한다").isPositive();
		UUID s3 = adoption.coreTaskSelection(revision, s2, "task-auto/v1", tasks, 0, null);
		UUID s4 = adoption.equalWeightPackage(revision, s3).orElseThrow();
		UUID bundle = adoption.bundle(revision, s2, s3, s4, "READY");
		adoption.adopt(revision, bundle, "SYSTEM", "be2-v3-port-sample", "INITIAL", T.plusSeconds(120));

		var fixed = fixedInputPort.fixedInput(revision).orElseThrow();
		var port = (tools.jackson.databind.node.ObjectNode) json.valueToTree(fixed);
		// 지금 포트 형식(BE3 확인 항목): 규칙 comparison·evidenceSpanIds, 과업 evidenceSpanIds·근거 상태, 날짜, 규칙 버전
		assertThat(port.path("eligibilityRules").size()).isPositive();
		assertThat(port.path("eligibilityRules").findValues("evidenceSpanIds")).isNotEmpty();
		assertThat(port.path("eligibilityRules").findValuesAsString("subject")).contains(subject);
		if ("PERFORMANCE".equals(subject)) {
			assertThat(port.path("eligibilityRules").toString()).contains("jointPerformanceCondition");
		}
		// BE3 필요 정보 포트(AnalysisNoticeSource.ruleTargets, BE3 11-12 1안): 신청 단위 noticeId별 목록, 각 대상 noticeId = 키.
		// 같은 버전을 쓰는 신청 단위가 둘이어도 둘 다 남는다(ruleId 하나로 펼치지 않음)
		UUID noticeId = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id = ?", UUID.class, revision);
		UUID sibling = UUID.randomUUID();
		var portTargets = analysisNotices.ruleTargets(Map.of(noticeId, revision, sibling, revision));
		assertThat(portTargets).containsOnlyKeys(noticeId, sibling);
		assertThat(portTargets.get(noticeId)).isNotEmpty().allSatisfy(t -> assertThat(t.noticeId()).isEqualTo(noticeId));
		assertThat(portTargets.get(sibling)).hasSameSizeAs(portTargets.get(noticeId))
			.allSatisfy(t -> assertThat(t.noticeId()).isEqualTo(sibling));
		if (targetCode != null) {
			assertThat(portTargets.get(noticeId)).anySatisfy(t -> {
				assertThat(t.subject()).isEqualTo(subject);
				assertThat(t.targets()).extracting(a509.sai42.analysis.api.AnalysisNoticeSource.Target::code).containsExactly(targetCode);
			});
		}
		assertThat(analysisNotices.ruleTargets(Map.of(UUID.randomUUID(), UUID.randomUUID()))).isEmpty();
		// ruleTargets: v3 targetCode가 있으면 대상 코드·원문 이름(BE3 11-12)
		var targetRules = ruleTargets.ruleTargets(java.util.List.of(revision)).get(revision);
		assertThat(targetRules).isNotEmpty();
		if (targetCode == null) {
			assertThat(targetRules).allSatisfy(r -> assertThat(r.targets()).isEmpty());
		} else {
			assertThat(targetRules).anySatisfy(r -> {
				assertThat(r.subject()).isEqualTo(subject);
				assertThat(r.targets()).extracting(a509.sai42.notice.fixedinput.NoticeRuleTargetService.Target::code)
					.containsExactly(targetCode);
				assertThat(r.targets().getFirst().name()).isNotBlank();
			});
		}
		assertThat(port.path("tasks").size()).isPositive();
		assertThat(port.path("tasks")).allSatisfy(t -> assertThat(t.path("evidenceSpanIds").size()).isPositive());
		assertThat(port.path("tasksArea").path("taskEvidenceState").asString()).isEqualTo("ADOPTED_013");
		assertThat(port.path("dates").isObject()).isTrue();
		assertThat(port.path("ruleVersions").isObject()).isTrue();

		var sample = json.createObjectNode();
		sample.put("_note", "BE2 v3 채택 표본(11-12, BE3 요청). AI v3 FINAL " + caseName + "을 실제 DB에 저장·봉인(v3)하고 S1~S4 → 채택까지 이은 뒤 "
			+ "고정 입력 포트(NoticeFixedInputSource.FixedInput)를 그대로 직렬화했다. 생성: PostprocessV3SampleStoreTest");
		sample.put("noticeVersionId", revision.toString());
		sample.put("bundleId", bundle.toString());
		sample.put("pointerSeq", fixed.pointerSeq());
		sample.put("resultSetId", set.toString());
		sample.put("sealSchemaVersion", jdbc.queryForObject("SELECT seal_schema_version FROM notice_result_set WHERE id = ?",
			String.class, set));
		sample.put("sealHash", jdbc.queryForObject("SELECT content_hash FROM notice_result_set WHERE id = ?", String.class, set));
		sample.set("be3Port", port);
		java.nio.file.Path out = java.nio.file.Path.of("build", "contract-samples", fileName);
		java.nio.file.Files.createDirectories(out.getParent());
		java.nio.file.Files.writeString(out, json.writerWithDefaultPrettyPrinter().writeValueAsString(sample) + System.lineSeparator());
	}

	// ---- 준비 ----

	/** 표본 요청의 문서·블록으로 006·P를 만든다(파일 해시는 표본 값). */
	@SuppressWarnings("unchecked")
	private void prepareDocuments(Map<String, Object> request) {
		Map<String, List<Map<String, Object>>> blocks = new LinkedHashMap<>();
		for (Object b : (List<Object>) request.get("blocks")) {
			Map<String, Object> block = (Map<String, Object>) b;
			Map<String, Object> parsed = new LinkedHashMap<>();
			parsed.put("blockId", block.get("blockId"));
			parsed.put("order", block.get("order"));
			parsed.put("kind", block.get("kind"));
			parsed.put("location", block.get("location"));
			parsed.put("text", block.get("text"));
			blocks.computeIfAbsent((String) block.get("documentId"), k -> new ArrayList<>()).add(parsed);
		}
		Map<String, Object> manifest = (Map<String, Object>) request.get("sourceManifest");
		for (Object d : (List<Object>) manifest.get("documents")) {
			Map<String, Object> doc = (Map<String, Object>) d;
			String label = (String) doc.get("documentId");
			String file = (String) doc.get("fileSha256");
			UUID document = document(label, file);
			documents.put(label, document);
			files.put(label, file);
			parses.put((String) doc.get("parseResultId"), parse(document, file, blocks.getOrDefault(label, List.of())));
		}
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(T.plusSeconds(60)), revision);
	}

	private String rewrite(String text) {
		String out = text.replace("\"nv-synthetic\"", "\"" + revision + "\"");
		for (var e : parses.entrySet()) {
			out = out.replace(e.getKey(), e.getValue());
		}
		for (var e : documents.entrySet()) {
			out = out.replace("\"" + e.getKey() + "\"", "\"" + e.getValue() + "\"");
		}
		return out;
	}

	private UUID attempt() {
		List<InputRef> inputs = new ArrayList<>();
		parses.forEach((sample, prs) -> inputs.add(new InputRef("PARSE:" + prs,
			files.get(documents.keySet().stream().filter(l -> sample.contains(l)).findFirst().orElseThrow()))));
		UUID attempt = setStore.startAttempt(revision, "structuring/v1", inputs, T).runId();
		assertThat(setStore.markProcessing(attempt, "aistr-" + UUID.randomUUID(), T.plusSeconds(1))).isTrue();
		return attempt;
	}

	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26V3" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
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
			    revision_status)
			VALUES (?, ?, 1, '000', '합성 데이터 플랫폼 구축', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", id, opportunity, "in-" + id, "cn-" + id);
		return id;
	}

	private UUID document(String label, String file) {
		UUID object = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class,
			                           storage_uri, mime_type)
			VALUES (?, ?, 'SHA-256', 2494, 'STORED', 'notice-attachment-v1', ?, 'application/pdf')
			""", object, file, "notice-attachments/2026/11/" + UUID.randomUUID() + ".pdf");
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, stored_object_id,
			                      content_hash)
			VALUES (?, ?, ?, 'SPECIFICATION_ATTACHMENT', ?, 'https://www.g2b.go.kr/f',
			        '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE', ?, ?)
			""", id, revision, "ntceSpecDocUrl-" + label, label + ".pdf", object, file);
		return id;
	}

	private String parse(UUID document, String file, List<Map<String, Object>> blocks) {
		UUID run = recorder.start(revision, document, 1, file, "test-policy", T).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, T, T.plus(Duration.ofMinutes(1)))).isTrue();
		String prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseResultId", prs);
		parsed.put("fileSha256", file);
		parsed.put("documentStatus", "PARSED");
		parsed.put("coverage", Map.of("state", "COMPLETE", "missingUnits", List.of(), "reasons", List.of()));
		parsed.put("blocks", blocks);
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", job);
		envelope.put("file", Map.of("sha256", file, "detectedFormat", "PDF"));
		envelope.put("parsedDocument", parsed);
		byte[] raw = json.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		parseStore.accept(run, new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARSED, "COMPLETE", "a".repeat(64),
			"pipe-1", "b".repeat(64)), null);
		return prs;
	}

	private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
	};

	private static String resource(String name) {
		try (InputStream in = Objects.requireNonNull(PostprocessV3SampleStoreTest.class.getResourceAsStream(BASE + name), name)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (java.io.IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
