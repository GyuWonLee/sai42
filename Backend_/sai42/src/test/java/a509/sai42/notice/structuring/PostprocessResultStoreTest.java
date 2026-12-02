package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.structuring.NoticeResultSetStore.InputRef;
import a509.sai42.notice.structuring.NoticeResultSetStore.Requirement;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.notice.structuring.PostprocessEvidenceLinker.Link;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Rejected;
import a509.sai42.notice.structuring.PostprocessResponseValidator.Validated;
import a509.sai42.support.IntegrationTest;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 ③-2·③-3 R 저장·근거 연결·봉인. 02-final 예시의 두 문서(SYNA·SYNB)를 실제로 파싱 저장하고(블록 원문 = 근거 인용),
 * 문서·P ID를 그 값으로 바꾼 뒤 AI처럼 지문·resultId를 다시 계산한 응답으로 확인한다.
 */
@IntegrationTest
class PostprocessResultStoreTest {

	private static final Instant T = Instant.parse("2026-11-09T01:00:00Z");
	private static final String FILE_A = "c7e6eff2e027a886912e2f5e4a1b601100de58bce4ab63ff304aafb399aba2af";
	private static final String FILE_B = "6b29238219575a2c8f9f5b706cae056d49b73d977926bd69d852b3f9a5d854da";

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
	a509.sai42.notice.query.AnalysisNoticeAdapter analysisNotices;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper json;

	UUID revision;
	UUID documentA;
	UUID documentB;
	String prsA;
	String prsB;

	@BeforeEach
	void setUp() {
		revision = revision();
		documentA = document(revision, "ntceSpecDocUrl1", "제안요청서.pdf", FILE_A);
		documentB = document(revision, "ntceSpecDocUrl2", "과업지시서.hwpx", FILE_B);
		prsA = parse(revision, documentA, FILE_A, "SYNA");
		prsB = parse(revision, documentB, FILE_B, "SYNB");
		finalize(revision);
	}

	@Test
	void 검증된_FINAL_응답을_R로_저장_근거연결_봉인하고_같은_resultId_재수신은_무시_다른_지문은_충돌이다() {
		PostprocessRequest request = request(false);
		Validated validated = validator.validate(request, json.valueToTree(response(false)));
		UUID attempt = attempt();

		var stored = resultStore.store(revision, attempt, request, validated);

		assertThat(stored.reused()).isFalse();
		Map<String, Object> set = jdbc.queryForMap("SELECT * FROM notice_result_set WHERE id = ?", stored.resultSetId());
		assertThat(set).containsEntry("set_status", "SEALED").containsEntry("processor_kind", "AI_STRUCTURING")
			.containsEntry("processor_version", "v4|notice-structure-0.1|seg-v2|v4-s1-e9fd22756051|v4-s2-dd22c7a042b4")
			.containsEntry("ai_result_id", validated.resultId().toString())
			.containsEntry("result_content_sha256", validated.resultContentSha256())
			.containsEntry("content_hash", stored.sealHash())
			.containsEntry("seal_schema_version", "notice-result-set-seal/v3");
		// 162 공고 한 줄 요약: R과 1:1, 봉인 전에 저장, 봉인 뒤에는 더 쓸 수 없다
		assertThat(jdbc.queryForMap("""
			SELECT summary_status, summary_text, source_unit_keys_json::text AS keys, human_review, opportunity_revision_id
			FROM notice_result_summary WHERE result_set_id = ?""", stored.resultSetId()))
			.containsEntry("summary_status", "AI_DRAFT").containsEntry("summary_text", "합성 데이터 플랫폼 구축 사업 공고")
			.containsEntry("keys", "[\"seg-v2:c326125f0aef:0\"]").containsEntry("human_review", "PENDING")
			.containsEntry("opportunity_revision_id", revision);
		assertThatThrownBy(() -> setStore.storeSummary(stored.resultSetId(),
			new ResultSummary("AI_DRAFT", "봉인 뒤", List.of(), "PENDING"))).hasMessageContaining("OPEN");
		assertThatThrownBy(() -> jdbc.update("DELETE FROM notice_result_summary WHERE result_set_id = ?", stored.resultSetId()))
			.isInstanceOf(DataAccessException.class);
		assertThat(jdbc.queryForList("SELECT input_key FROM notice_result_set_input WHERE result_set_id = ? ORDER BY input_key",
			String.class, stored.resultSetId())).containsExactlyInAnyOrder("PARSE:" + prsA, "PARSE:" + prsB);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM requirement WHERE result_set_id = ?", Integer.class,
			stored.resultSetId())).isEqualTo(3);

		// 013: 저장한 항목의 근거가 모두 009로 대조되어 연결됨
		var links = stored.evidence().links();
		assertThat(stored.evidence().failures()).isEmpty();
		assertThat(links).extracting(Link::entityType).contains(PostprocessEvidenceLinker.REQUIREMENT,
			PostprocessEvidenceLinker.ELIGIBILITY_RULE, PostprocessEvidenceLinker.EVALUATION_CRITERION,
			PostprocessEvidenceLinker.SUBMISSION_REQUIREMENT);
		assertThat(jdbc.queryForList("""
			SELECT DISTINCT r.item_id FROM requirement r JOIN entity_evidence e ON e.entity_id = r.id AND e.entity_type = 'REQUIREMENT'
			WHERE r.result_set_id = ?""", String.class, stored.resultSetId())).containsExactlyInAnyOrder("D-4", "T-5", "D-6");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM entity_evidence WHERE result_set_id = ?", Integer.class,
			stored.resultSetId())).isEqualTo(links.size());
		// 봉인 뒤에는 013을 더 쓸 수 없고, 같은 해시라도 다른 봉인 형식으로는 다시 봉인할 수 없다
		Link first = links.get(0);
		assertThatThrownBy(() -> setStore.storeEvidence(stored.resultSetId(), List.of(new Link(IdGenerator.newId(),
			first.entityType(), first.entityId(), first.itemId(), null, "EQUIVALENT", first.evidenceSpanId(), first.spanKey()))))
			.hasMessageContaining("OPEN");
		assertThatThrownBy(() -> setStore.seal(stored.resultSetId(), stored.sealHash(), "notice-result-set-seal/v1"))
			.hasMessageContaining("다른 봉인 형식");
		assertThat(setStore.seal(stored.resultSetId(), stored.sealHash(), ResultSetSealHash.SCHEMA)).isEqualTo("ALREADY_SEALED");

		// 같은 resultId·같은 지문 재수신 → 기존 R 그대로(쓰기 없음)
		var again = resultStore.store(revision, attempt, request, validated);
		assertThat(again.reused()).isTrue();
		assertThat(again.resultSetId()).isEqualTo(stored.resultSetId());
		assertThat(again.sealHash()).isEqualTo(stored.sealHash());

		// 같은 resultId·다른 지문 → 충돌
		Validated other = new Validated(validated.phase(), validated.resultId(), "f".repeat(64), validated.outcomes(),
			validated.areaReadiness(), null, validated.response());
		assertThatThrownBy(() -> resultStore.store(revision, attempt, request, other))
			.isInstanceOf(Rejected.class).hasMessageStartingWith("RESULT_ID_CONFLICT");
	}

	@Test
	void 근거를_대조하지_못한_항목이_있으면_R을_만들지_않고_거절하며_재전달도_같은_판단이다() {
		// 요청 입력에서 SYNB를 빼면 T-5·D-6 근거(SYNB)는 이 R의 입력이 아니다
		PostprocessRequest request = request(true);
		Validated validated = validator.validate(request, json.valueToTree(response(true)));
		UUID attempt = attempt();

		Rejected first = catchRejected(() -> resultStore.store(revision, attempt, request, validated));
		Rejected second = catchRejected(() -> resultStore.store(revision, attempt, request, validated));

		assertThat(first.code()).isEqualTo(PostprocessResultStore.EVIDENCE_UNRESOLVED);
		assertThat(first.detail()).isNotEmpty().containsEntry("REQUIREMENT/T-5/SYNB-section0-P0001@853a996d1e78",
			"EVIDENCE_SOURCE_MISMATCH");
		assertThat(first.detail().keySet()).allMatch(k -> k.startsWith("REQUIREMENT/T-5/") || k.startsWith("REQUIREMENT/D-6/"));
		assertThat(second.code()).isEqualTo(first.code());
		assertThat(second.detail()).isEqualTo(first.detail());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_result_set WHERE ai_result_id = ?", Integer.class,
			validated.resultId().toString())).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_result_set WHERE opportunity_revision_id = ?",
			Integer.class, revision)).isZero();
	}

	@Autowired
	NoticeAdoptionService adoption;

	@Autowired
	a509.sai42.notice.fixedinput.ExtractionCandidateMatcher matcher;

	@Autowired
	a509.sai42.notice.fixedinput.CoreTaskEvidenceSpans coreTaskEvidenceSpans;

	@Autowired
	a509.sai42.notice.fixedinput.NoticeFixedInputService fixedInputService;

	@Test
	void 추출_후보는_인용이_가리키는_009를_013으로_가리키는_채택_행이_하나일_때만_자동_대응한다() throws Exception {
		// 실제 저장·봉인(두 문서 입력) → S1~S4 → 채택 묶음 B
		PostprocessRequest request = request(false);
		Validated validated = validator.validate(request, json.valueToTree(response(false)));
		UUID set = resultStore.store(revision, attempt(), request, validated).resultSetId();
		List<String> areas = jdbc.queryForList("SELECT area FROM notice_result_set_area WHERE result_set_id = ? ORDER BY area",
			String.class, set);
		UUID s1 = adoption.inputSelection(revision, "select/v1", 2, List.of(
			new NoticeAdoptionService.InputItem("PARSE:" + prsA, "DOCUMENT", FILE_A, "REQUIRED", areas, null, null),
			new NoticeAdoptionService.InputItem("PARSE:" + prsB, "DOCUMENT", FILE_B, "REQUIRED", areas, null, null)));
		UUID s2 = adoption.reviewSnapshot(revision, s1, "agg/v1", true, null, List.of(
				new NoticeAdoptionService.InputAdoption("PARSE:" + prsA, set, areas),
				new NoticeAdoptionService.InputAdoption("PARSE:" + prsB, set, areas)),
			List.of(new NoticeAdoptionService.Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 2))), Map.of());
		Map<String, UUID> requirement = new LinkedHashMap<>();
		jdbc.queryForList("SELECT id, item_id FROM requirement WHERE result_set_id = ? ORDER BY requirement_order", set)
			.forEach(r -> requirement.put((String) r.get("item_id"), (UUID) r.get("id")));
		UUID s3 = adoption.coreTaskSelection(revision, s2, "task/v1", List.of(
			new NoticeAdoptionService.TaskItem(requirement.get("D-4"), set, "ADOPTED", "core-1", null, null, List.of()),
			new NoticeAdoptionService.TaskItem(requirement.get("T-5"), set, "ADOPTED", "core-2", null, null, List.of()),
			new NoticeAdoptionService.TaskItem(requirement.get("D-6"), set, "MERGED", null, "core-1", null, List.of())), 0, null);
		UUID s4 = adoption.equalWeightPackage(revision, s3).orElseThrow();
		UUID bundle = adoption.bundle(revision, s2, s3, s4, "READY");
		adoption.adopt(revision, bundle, "SYSTEM", "test", "INITIAL", T.plusSeconds(120));

		// BE3 1단계 추출 합성 표본(11-09, BE3)의 문서 id를 이 테스트 문서로 바꾼다
		String sample = resource("../be3-extraction-sample/1_ready_with_evidence_extraction.json")
			.replace("01a1beb6-552c-7513-b713-5598714feb53", documentA.toString())
			.replace("01a1beb6-5530-72df-ac40-1c3ade653905", documentB.toString());
		var tree = (tools.jackson.databind.node.ObjectNode) json.readTree(sample);
		tree.remove("_note");
		var extraction = json.treeToValue(tree, a509.sai42.analysis.llm.api.DocumentExtractionResponse.class);

		var matched = matcher.match(revision, extraction);

		UUID n2 = jdbc.queryForObject("SELECT id FROM eligibility_rule WHERE result_set_id = ? AND item_id = 'n2'", UUID.class, set);
		assertThat(matched.bundleId()).isEqualTo(bundle);
		assertThat(matched.pointerSeq()).isEqualTo(1);
		// BE3 11-09 확정 규칙:
		// - p2-b5는 NOT 묶음(n7)을 빼면 조건 n9 하나(EVIDENCE_013)
		// - p2-b3은 OR 묶음(n3)을 빼도 n4·n5로 갈리지만, 후보 제목이 n4 조건 원문과 완전히 같아 n4(EXACT_TEXT)
		// - 평가는 012 근거가 배점 칸만 가리켜 013으로는 안 맞고, 012 title = 후보 제목 + 같은 문서·쪽이라 TITLE_EXACT
		UUID n4 = jdbc.queryForObject("SELECT id FROM eligibility_rule WHERE result_set_id = ? AND item_id = 'n4'", UUID.class, set);
		UUID n9 = jdbc.queryForObject("SELECT id FROM eligibility_rule WHERE result_set_id = ? AND item_id = 'n9'", UUID.class, set);
		Map<String, UUID> criterion = new LinkedHashMap<>();
		jdbc.queryForList("SELECT id, item_id FROM evaluation_criterion WHERE result_set_id = ?", set)
			.forEach(r -> criterion.put((String) r.get("item_id"), (UUID) r.get("id")));
		Map<String, UUID> expected = new LinkedHashMap<>();
		expected.put("elig-1", n2);
		expected.put("elig-2", n4);
		expected.put("elig-3", n9);
		expected.put("eval-1", criterion.get("V-2/I1"));
		expected.put("eval-2", criterion.get("V-2/I2"));
		expected.put("eval-3", criterion.get("V-2/I4"));
		expected.put("task-1", requirement.get("D-4"));
		expected.put("task-2", requirement.get("T-5"));
		assertThat(matched.candidateIds()).containsExactlyInAnyOrderEntriesOf(expected);
		assertThat(matched.unmatched()).isEmpty();
		assertThat(matched.unmatchedTasks()).isEmpty();
		assertThat(matched.complete()).isTrue();
		assertThat(matched.matchRules()).containsEntry("elig-1", "EVIDENCE_013").containsEntry("elig-2", "EXACT_TEXT")
			.containsEntry("elig-3", "EVIDENCE_013").containsEntry("eval-1", "TITLE_EXACT").containsEntry("eval-2", "TITLE_EXACT")
			.containsEntry("eval-3", "TITLE_EXACT").containsEntry("task-1", "EVIDENCE_013").containsEntry("task-2", "EVIDENCE_013");

		// 전부 대응이 아니면 포트에 돌려주지 않는다: 과업 후보 하나를 빼면 채택 과업 core-2가 남아 미완
		var tree2 = (tools.jackson.databind.node.ObjectNode) json.readTree(sample);
		tree2.remove("_note");
		var candidates2 = (tools.jackson.databind.node.ArrayNode) tree2.get("candidates");
		for (int i = candidates2.size() - 1; i >= 0; i--) {
			if ("task-2".equals(candidates2.get(i).path("candidateId").asString())) {
				candidates2.remove(i);
			}
		}
		var partial = matcher.match(revision, json.treeToValue(tree2, a509.sai42.analysis.llm.api.DocumentExtractionResponse.class));
		assertThat(partial.unmatchedTasks()).containsExactly(requirement.get("T-5"));
		assertThat(partial.complete()).isFalse();

		// 9.6 과업 근거: 대표 011 + MERGED 구성원의 013 DIRECT·EQUIVALENT 009
		var taskSpans = coreTaskEvidenceSpans.evidenceSpanIds(fixedInputService.fixedInput(revision));
		List<UUID> synb = jdbc.queryForList("SELECT id FROM evidence_span WHERE span_key LIKE ? ORDER BY span_key", UUID.class,
			prsB + ":%");
		List<UUID> d4 = List.of(span(prsA, "SYNA-p4-b4"), span(prsA, "SYNA-p4-b5"), span(prsA, "SYNA-p4-b6"));
		assertThat(taskSpans).containsOnlyKeys(requirement.get("D-4"), requirement.get("T-5"));
		assertThat(taskSpans.get(requirement.get("T-5"))).containsExactlyInAnyOrderElementsOf(synb);
		// core-1 = D-4 자신의 근거 + MERGED 구성원 D-6의 근거(SYNB)
		List<UUID> core1 = new java.util.ArrayList<>(d4);
		core1.addAll(synb);
		assertThat(taskSpans.get(requirement.get("D-4"))).containsExactlyInAnyOrderElementsOf(core1).doesNotHaveDuplicates();
		// BE3 포트(CoreTask.evidenceSpanIds)에 같은 값이 실리고, 모든 과업에 근거가 있어 과업 영역은 READY
		var portInput = fixedInputPort.fixedInput(revision).orElseThrow();
		assertThat(portInput.tasksArea().status())
			.isEqualTo(a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.READY_DATA);
		assertThat(portInput.tasks()).hasSize(2).allSatisfy(t ->
			assertThat(t.evidenceSpanIds()).containsExactlyInAnyOrderElementsOf(taskSpans.get(t.taskId())));
		// 자격 규칙 근거(BE3): 포트 규칙마다 노드 자신의 013 009가 실린다
		var ruleSpans = coreTaskEvidenceSpans.ruleEvidenceSpanIds(
			portInput.eligibilityRules().stream().map(a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule::ruleId).toList());
		assertThat(portInput.eligibilityRules()).isNotEmpty().allSatisfy(r ->
			assertThat(r.evidenceSpanIds()).containsExactlyElementsOf(ruleSpans.get(r.ruleId())));
		assertThat(portInput.eligibilityRules()).anySatisfy(r -> assertThat(r.evidenceSpanIds()).isNotEmpty());
		// 과업 근거 상태(BE3 11-10): 이 채택의 TASK R에는 013이 있다
		assertThat(coreTaskEvidenceSpans.adoptionHasRequirementEvidence(fixedInputService.fixedInput(revision))).isTrue();
		assertThat(portInput.tasksArea().taskEvidenceState())
			.isEqualTo(a509.sai42.analysis.input.NoticeFixedInputSource.TaskEvidenceState.ADOPTED_013);
		assertThat(portInput.eligibilityArea().taskEvidenceState()).isNull();
		// 인용마다 009 하나, 위치는 인용 원문, 문서는 요청 입력 문서
		assertThat(matched.citationSpans().get("task-1")).hasSize(3)
			.allSatisfy(s -> assertThat(s.documentId()).isEqualTo(documentA));
		assertThat(matched.citationSpans().get("task-2")).isNotEmpty()
			.allSatisfy(s -> assertThat(s.documentId()).isEqualTo(documentB));
		assertThat(matched.citationSpans().get("elig-1")).singleElement()
			.satisfies(s -> assertThat(s.spanId()).isEqualTo(span(prsA, "SYNA-p2-b2")));
		// BE3 포트 레코드 불변식(한 고정 ID에 한 후보, 인용 대응은 대응된 후보만)을 그대로 통과
		new a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CandidateMapping(matched.candidateIds(),
			matched.bundleId(), matched.pointerSeq(), T, a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.ApprovalSource.AUTO_MATCH,
			matched.citationSpans());

		// 포트 어댑터(BE3 A안): 스위치가 꺼져 있으면 계산·저장 없이 empty
		var off = new a509.sai42.notice.fixedinput.NoticeExtractionCandidateMappingAdapter(matcher, mappingStore, false);
		assertThat(off.findMapping(revision, extraction)).isEmpty();
		// 이 시험의 공고 판만 센다(시험 DB는 다른 시험과 함께 쓴다)
		assertThat(jdbc.queryForObject("SELECT count(*) FROM extraction_candidate_mapping WHERE opportunity_revision_id = ?",
			Integer.class, revision)).isZero();
		// 켜면 전부 대응은 AUTO_MATCH 승인으로 한 번 저장하고, 같은 입력은 approvedAt까지 같은 값을 돌려준다
		var adapter = new a509.sai42.notice.fixedinput.NoticeExtractionCandidateMappingAdapter(matcher, mappingStore, true);
		var mapping = adapter.findMapping(revision, extraction).orElseThrow();
		assertThat(mapping.candidateIds()).containsExactlyInAnyOrderEntriesOf(expected);
		assertThat(mapping.bundleId()).isEqualTo(bundle);
		assertThat(mapping.pointerSeq()).isEqualTo(1);
		assertThat(mapping.approvalSource())
			.isEqualTo(a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.ApprovalSource.AUTO_MATCH);
		assertThat(mapping.citationSpans()).isEqualTo(matched.citationSpans());
		assertThat(adapter.findMapping(revision, extraction).orElseThrow()).isEqualTo(mapping);
		// 대응 규칙 버전을 올리면(BE3 11-10 협의) 같은 입력도 새로 계산해 새 행을 만들고, 예전 버전 행은 그대로 남는다
		var v1 = mappingStore.find(revision, extraction.checksum(), bundle, 1, "candidate-matcher/v1").orElseThrow();
		var v2 = mappingStore.saveIfAbsent(revision, extraction.checksum(), matched, "candidate-matcher/v2-test");
		assertThat(v2.id()).isNotEqualTo(v1.id());
		assertThat(mappingStore.saveIfAbsent(revision, extraction.checksum(), matched, "candidate-matcher/v2-test").id())
			.isEqualTo(v2.id());
		assertThat(mappingStore.find(revision, extraction.checksum(), bundle, 1, "candidate-matcher/v1").orElseThrow().id())
			.isEqualTo(v1.id());
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM extraction_candidate_mapping WHERE opportunity_revision_id = ? AND extraction_checksum = ?""",
			Integer.class, revision, extraction.checksum())).isEqualTo(2);
		// 포트 어댑터는 현재 버전(candidate-matcher/v1) 행만 쓴다
		assertThat(adapter.findMapping(revision, extraction).orElseThrow()).isEqualTo(mapping);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM extraction_candidate_mapping WHERE opportunity_revision_id = ? AND extraction_checksum = ?
			  AND mapping_status = 'APPROVED' AND matcher_version = 'candidate-matcher/v1'
			  AND match_rules ->> 'elig-2' = 'EXACT_TEXT'""", Integer.class, revision, extraction.checksum())).isEqualTo(1);
		// 미완(과업 하나 빠짐)은 empty + PENDING_REVIEW(사람 검토 대기) 행
		var partialExtraction = json.treeToValue(tree2, a509.sai42.analysis.llm.api.DocumentExtractionResponse.class);
		assertThat(adapter.findMapping(revision, partialExtraction)).isEmpty();
		assertThat(jdbc.queryForMap("""
			SELECT mapping_status, approval_source, approved_at, unmatched_tasks::text AS tasks FROM extraction_candidate_mapping
			WHERE extraction_checksum = ?""", partialExtraction.checksum()))
			.containsEntry("mapping_status", "PENDING_REVIEW").containsEntry("approval_source", null)
			.containsEntry("approved_at", null).containsEntry("tasks", "[\"" + requirement.get("T-5") + "\"]");
		// 승인 행은 남은 후보·과업이 있으면 저장되지 않는다(DB 검사)
		assertThatThrownBy(() -> jdbc.update("""
			UPDATE extraction_candidate_mapping SET mapping_status = 'APPROVED', approval_source = 'AUTO_MATCH',
			    approved_at = CURRENT_TIMESTAMP WHERE extraction_checksum = ?""", partialExtraction.checksum()))
			.isInstanceOf(DataAccessException.class);

		// 조건 일괄 조회(BE3 회사 단위 필요 정보): 넘긴 버전의 채택 010 = 분석 입력과 같은 행, 모르는 버전은 뺀다
		UUID unknown = UUID.randomUUID();
		var byVersion = ruleTargets.ruleTargets(List.of(unknown, revision));
		assertThat(byVersion).containsOnlyKeys(revision);
		var fixedRules = fixedInputService.fixedInput(revision).eligibilityRules();
		assertThat(byVersion.get(revision)).extracting(a509.sai42.notice.fixedinput.NoticeRuleTargetService.RuleTarget::ruleId)
			.containsExactlyElementsOf(fixedRules.stream().map(r -> r.ruleId()).toList());
		UUID noticeId = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id = ?", UUID.class, revision);
		assertThat(byVersion.get(revision)).allSatisfy(t -> {
			assertThat(t.noticeId()).isEqualTo(noticeId);
			assertThat(t.parentNoticeId()).isEqualTo(noticeId);
			assertThat(t.targets()).isEmpty();
		});
		assertThat(byVersion.get(revision)).filteredOn(t -> t.ruleId().equals(n4)).singleElement().satisfies(t -> {
			assertThat(t.subject()).isEqualTo("PERFORMANCE");
			assertThat(t.ruleKind()).isEqualTo("CONDITION");
			assertThat(t.requirement()).startsWith(jdbc.queryForObject("SELECT title FROM eligibility_rule WHERE id = ?",
				String.class, n4));
		});
		assertThat(byVersion.get(revision)).filteredOn(t -> "LOGICAL".equals(t.ruleKind())).allSatisfy(t ->
			assertThat(t.subject()).isNull());
		List<UUID> tooMany = new java.util.ArrayList<>();
		for (int i = 0; i <= a509.sai42.notice.fixedinput.NoticeRuleTargetService.MAX_VERSIONS; i++) {
			tooMany.add(UUID.randomUUID());
		}
		assertThatThrownBy(() -> ruleTargets.ruleTargets(tooMany)).isInstanceOf(IllegalArgumentException.class);
	}

	@Autowired
	a509.sai42.analysis.input.NoticeFixedInputSource fixedInputPort;

	@Autowired
	a509.sai42.notice.fixedinput.NoticeRuleTargetService ruleTargets;

	@Autowired
	a509.sai42.notice.fixedinput.ExtractionCandidateMappingStore mappingStore;

	@Autowired
	CoreTaskAutoSelection coreTaskAuto;

	@Test
	void 임시_자동_규칙은_TASK_항목마다_과업_키를_주고_산출물은_빼며_균등_가중치로_채택까지_간다() {
		PostprocessRequest request = request(false);
		Validated validated = validator.validate(request, json.valueToTree(response(false)));
		UUID set = resultStore.store(revision, attempt(), request, validated).resultSetId();
		List<String> areas = jdbc.queryForList("SELECT area FROM notice_result_set_area WHERE result_set_id = ? ORDER BY area",
			String.class, set);
		UUID s1 = adoption.inputSelection(revision, "select/v1", 2, List.of(
			new NoticeAdoptionService.InputItem("PARSE:" + prsA, "DOCUMENT", FILE_A, "REQUIRED", areas, null, null),
			new NoticeAdoptionService.InputItem("PARSE:" + prsB, "DOCUMENT", FILE_B, "REQUIRED", areas, null, null)));
		UUID s2 = adoption.reviewSnapshot(revision, s1, "agg/v1", true, null, List.of(
				new NoticeAdoptionService.InputAdoption("PARSE:" + prsA, set, areas),
				new NoticeAdoptionService.InputAdoption("PARSE:" + prsB, set, areas)),
			List.of(new NoticeAdoptionService.Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 2))), Map.of());

		CoreTaskAutoSelection.Result result = coreTaskAuto.select(revision, s2, set);

		List<Map<String, Object>> tasks = jdbc.queryForList(
			"SELECT id, item_id FROM requirement WHERE result_set_id = ? AND requirement_type = 'TASK' ORDER BY requirement_order", set);
		int deliverables = jdbc.queryForObject(
			"SELECT count(*) FROM requirement WHERE result_set_id = ? AND requirement_type = 'DELIVERABLE'", Integer.class, set);
		assertThat(tasks).isNotEmpty();
		assertThat(result.status()).isEqualTo(CoreTaskAutoSelection.Status.SELECTED);
		assertThat(result.coreTaskCount()).isEqualTo(tasks.size());
		assertThat(result.mergedCount()).isZero();
		assertThat(result.excludedCount()).isEqualTo(deliverables);
		assertThat(jdbc.queryForObject("SELECT task_selection_policy_version FROM notice_core_task_selection WHERE id = ?",
			String.class, result.taskSelectionId())).isEqualTo(CoreTaskAutoSelection.POLICY_VERSION);
		assertThat(jdbc.queryForList("""
			SELECT core_task_key FROM notice_core_task_selection_item
			WHERE task_selection_id = ? AND disposition = 'ADOPTED' ORDER BY core_task_key""", String.class,
			result.taskSelectionId())).containsExactlyElementsOf(
			tasks.stream().map(t -> "auto/" + t.get("item_id")).sorted().toList());
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM notice_core_task_selection_item
			WHERE task_selection_id = ? AND disposition = 'EXCLUDED' AND reason = ?""", Integer.class,
			result.taskSelectionId(), CoreTaskAutoSelection.REASON_DELIVERABLE)).isEqualTo(deliverables);
		// 같은 입력으로 다시 부르면 같은 S3·S4를 돌려준다
		assertThat(coreTaskAuto.select(revision, s2, set)).isEqualTo(result);

		// 묶음·채택까지 가면 BE3 포트에 과업이 근거와 함께 READY로 나간다(과업마다 근거 1개 이상)
		UUID bundle = adoption.bundle(revision, s2, result.taskSelectionId(), result.weightPackageId(), "READY");
		adoption.adopt(revision, bundle, "SYSTEM", "test", "INITIAL", T.plusSeconds(120));
		var port = fixedInputPort.fixedInput(revision).orElseThrow();
		assertThat(port.tasksArea().status()).isEqualTo(a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.READY_DATA);
		assertThat(port.tasks()).hasSize(tasks.size()).allSatisfy(t -> assertThat(t.evidenceSpanIds()).isNotEmpty());
		assertThat(port.weights()).hasSize(tasks.size()).allSatisfy(w -> assertThat(w.weight()).isEqualByComparingTo("1"));
	}

	@Test
	void v2_이전에_봉인된_같은_resultId의_R은_돌려주지_않고_새_S2_채택에도_쓸_수_없다() {
		PostprocessRequest request = request(false);
		Validated validated = validator.validate(request, json.valueToTree(response(false)));
		// 방식(형식 칸 없이 봉인, 013 없음)으로 남은 R을 흉내 낸다
		UUID att = attempt();
		UUID legacy = setStore.open(revision, att, new SetSpec("AI_STRUCTURING", "v4|s1|s2", "postprocess/v1", Map.of(),
			validated.resultId().toString(), validated.resultContentSha256()), List.of());
		assertThat(setStore.sealWithoutSchema(legacy, "legacy-hash")).isEqualTo("SEALED");

		assertThatThrownBy(() -> resultStore.store(revision, att, request, validated))
			.isInstanceOf(Rejected.class).hasMessage(PostprocessResultStore.RESULT_SET_LEGACY_SEAL);
		assertThat(jdbc.queryForMap("SELECT content_hash, seal_schema_version FROM notice_result_set WHERE id = ?", legacy))
			.containsEntry("content_hash", "legacy-hash").containsEntry("seal_schema_version", null);

		UUID s1 = adoption.inputSelection(revision, "select/v1", 1, List.of(
			new NoticeAdoptionService.InputItem("PARSE:" + prsA, "DOCUMENT", FILE_A, "REQUIRED", List.of("TASK"), null, null)));
		assertThatThrownBy(() -> adoption.reviewSnapshot(revision, s1, "agg/v1", true, null,
			List.of(new NoticeAdoptionService.InputAdoption("PARSE:" + prsA, legacy, List.of("TASK"))),
			List.of(new NoticeAdoptionService.Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 1))), Map.of()))
			.isInstanceOf(DataAccessException.class).hasMessageContaining("봉인 형식 v2");
		// 요약 도입 전 v2 봉인본(013 근거 대조 후)은 그대로 채택할 수 있다(요약 없음)
		setStore.finishAttempt(att, "FAILED", java.time.Instant.now(), "TEST_DONE", null);
		UUID v2 = setStore.open(revision, attempt(), new SetSpec("AI_STRUCTURING", "v4|s1|s2", "postprocess/v2", Map.of(),
			IdGenerator.newId().toString(), "b".repeat(64)), List.of(new NoticeResultSetStore.Input("PARSE:" + prsA, "DOCUMENT", documentA,
			jdbc.queryForObject("SELECT id FROM notice_document_parse_result WHERE parse_result_id = ?", UUID.class, prsA), null, FILE_A,
			Map.of())));
		setStore.storeItems(v2, List.of(new NoticeResultSetStore.Outcome("PARSE:" + prsA, "PROCESSED", true, Map.of())),
			List.of(new NoticeResultSetStore.Area("TASK", "SUCCEEDED", 0)), List.of());
		assertThat(setStore.seal(v2, "v2-hash", ResultSetSealHash.SCHEMA_V2)).isEqualTo("SEALED");
		UUID s1v2 = adoption.inputSelection(revision, "select/v1-v2", 1, List.of(
			new NoticeAdoptionService.InputItem("PARSE:" + prsA, "DOCUMENT", FILE_A, "REQUIRED", List.of("TASK"), null, null)));
		assertThat(adoption.reviewSnapshot(revision, s1v2, "agg/v1", true, null,
			List.of(new NoticeAdoptionService.InputAdoption("PARSE:" + prsA, v2, List.of("TASK"))),
			List.of(new NoticeAdoptionService.Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 1))), Map.of())).isNotNull();
	}

	@Test
	void 근거_연결_013은_같은_R의_항목과_같은_공고_버전_009만_한_번씩_저장된다() {
		UUID setA = setStore.open(revision, null, normalizerSpec(), List.of());
		UUID setB = setStore.open(revision, null, normalizerSpec(), List.of());
		UUID taskA = IdGenerator.newId();
		UUID taskB = IdGenerator.newId();
		setStore.storeItems(setA, List.of(), List.of(), List.of(new Requirement(taskA, null, "t-a", 0, "TASK", "a", "a", true, "/a")));
		setStore.storeItems(setB, List.of(), List.of(), List.of(new Requirement(taskB, null, "t-b", 0, "TASK", "b", "b", true, "/b")));
		UUID span = span(prsA, "SYNA-p1-b1");
		UUID otherRevision = revision();
		UUID otherDocument = document(otherRevision, "ntceSpecDocUrl1", "제안요청서.pdf", FILE_A);
		String otherPrs = parse(otherRevision, otherDocument, FILE_A, "SYNA");
		UUID otherRevisionSpan = span(otherPrs, "SYNA-p1-b1");

		assertThat(setStore.storeEvidence(setA, List.of(link(taskA, "t-a", span)))).isEqualTo(1);
		// 같은 연결 두 번
		assertThatThrownBy(() -> setStore.storeEvidence(setA, List.of(link(taskA, "t-a", span))))
			.isInstanceOf(DataAccessException.class);
		// 다른 R의 항목
		assertThatThrownBy(() -> setStore.storeEvidence(setA, List.of(link(taskB, "t-b", span))))
			.hasMessageContaining("없습니다");
		// json_item_id가 대상 항목과 다름
		assertThatThrownBy(() -> setStore.storeEvidence(setA, List.of(new Link(IdGenerator.newId(), "REQUIREMENT", taskA, "t-x",
			null, "EQUIVALENT", span, null)))).hasMessageContaining("json_item_id");
		// 다른 공고 버전 문서의 009
		assertThatThrownBy(() -> setStore.storeEvidence(setA, List.of(link(taskA, "t-a", otherRevisionSpan))))
			.hasMessageContaining("같은 공고 버전");
		// 수정·삭제 금지
		assertThatThrownBy(() -> jdbc.update("UPDATE entity_evidence SET explanation = 'x' WHERE result_set_id = ?", setA))
			.hasMessageContaining("바꾸거나 지울 수 없습니다");
		assertThatThrownBy(() -> jdbc.update("DELETE FROM entity_evidence WHERE result_set_id = ?", setA))
			.hasMessageContaining("바꾸거나 지울 수 없습니다");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM entity_evidence WHERE result_set_id = ?", Integer.class, setA))
			.isEqualTo(1);
	}

	@Autowired
	org.springframework.transaction.support.TransactionTemplate tx;

	@Test
	void 근거_연결_저장과_v2_봉인_함수는_PUBLIC이_실행할_수_없고_권한_정리한_앱_역할만_실행한다() {
		String role = "be2_r_app_" + UUID.randomUUID().toString().substring(0, 8);
		String schema = jdbc.queryForObject("SELECT current_schema()", String.class);
		String store = "fn_be2_store_entity_evidence(uuid,jsonb)";
		String seal = "fn_be2_seal_result_set(uuid,text,text)";
		UUID set = setStore.open(revision, null, normalizerSpec(), List.of());
		UUID task = IdGenerator.newId();
		setStore.storeItems(set, List.of(), List.of(), List.of(new Requirement(task, null, "t-p", 0, "TASK", "p", "p", true, "/p")));
		String row = "[{\"id\":\"" + IdGenerator.newId() + "\",\"evidence_span_id\":\"" + span(prsA, "SYNA-p1-b1")
			+ "\",\"entity_type\":\"REQUIREMENT\",\"entity_id\":\"" + task + "\",\"json_item_id\":\"t-p\",\"link_role\":\"DIRECT\"}]";
		tx.executeWithoutResult(s -> {
			jdbc.execute("CREATE ROLE " + role + " NOLOGIN");
			jdbc.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + role);
		});
		try {
			// 스키마 접근만 있는 역할: 실행 권한 없음(PUBLIC 회수)
			for (String fn : List.of(store, seal)) {
				assertThat(jdbc.queryForObject("SELECT has_function_privilege(?, ?, 'EXECUTE')", Boolean.class, role, fn))
					.as(fn).isFalse();
			}
			assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
				jdbc.execute("SET LOCAL ROLE " + role);
				jdbc.queryForObject("SELECT fn_be2_store_entity_evidence(?::uuid, ?::jsonb)", Integer.class, set, row);
			})).rootCause().isInstanceOfSatisfying(java.sql.SQLException.class,
				e -> assertThat(e.getSQLState()).as("insufficient_privilege").isEqualTo("42501"));

			// 권한 정리 뒤: 013 직접 DML은 없고 함수 실행만 된다
			tx.executeWithoutResult(s -> {
				jdbc.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON entity_evidence TO " + role); // 공통 grants 재실행 상황
				jdbc.execute("SELECT fn_be2_restrict_entity_evidence_privileges('" + role + "')");
			});
			for (String privilege : List.of("INSERT", "UPDATE", "DELETE")) {
				assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, 'entity_evidence', ?)", Boolean.class, role, privilege))
					.as(privilege).isFalse();
			}
			assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, 'entity_evidence', 'SELECT')", Boolean.class, role))
				.isTrue();
			assertThat(jdbc.queryForObject("SELECT has_function_privilege(?, 'fn_be2_restrict_entity_evidence_privileges(name)', 'EXECUTE')",
				Boolean.class, role)).isFalse();
			Integer stored = tx.execute(s -> {
				jdbc.execute("SET LOCAL ROLE " + role);
				return jdbc.queryForObject("SELECT fn_be2_store_entity_evidence(?::uuid, ?::jsonb)", Integer.class, set, row);
			});
			assertThat(stored).isEqualTo(1);
			String sealed = tx.execute(s -> {
				jdbc.execute("SET LOCAL ROLE " + role);
				return jdbc.queryForObject("SELECT fn_be2_seal_result_set(?::uuid, 'h-' || ?::text, 'notice-result-set-seal/v2')",
					String.class, set, set);
			});
			assertThat(sealed).isEqualTo("SEALED");
			// 소유 역할에는 적용하지 않는다
			String owner = jdbc.queryForObject("SELECT pg_get_userbyid(relowner) FROM pg_class WHERE oid = 'entity_evidence'::regclass",
				String.class);
			assertThatThrownBy(() -> jdbc.execute("SELECT fn_be2_restrict_entity_evidence_privileges('" + owner + "')"))
				.hasMessageContaining("소유 역할");
		} finally {
			tx.executeWithoutResult(s -> {
				jdbc.execute("REVOKE ALL ON entity_evidence FROM " + role);
				jdbc.execute("REVOKE ALL ON FUNCTION " + store + ", " + seal + " FROM " + role);
				jdbc.execute("REVOKE USAGE ON SCHEMA " + schema + " FROM " + role);
				jdbc.execute("DROP ROLE " + role);
			});
		}
	}

	@Test
	void 봉인_칸_목록은_저장_테이블의_내용_칸과_같다() {
		assertThat(columns("eligibility_rule", "parent_rule_id"))
			.containsExactlyInAnyOrderElementsOf(ResultSetSealHash.ELIGIBILITY_RULE_FIELDS);
		assertThat(columns("evaluation_criterion", "parent_criterion_id"))
			.containsExactlyInAnyOrderElementsOf(ResultSetSealHash.EVALUATION_CRITERION_FIELDS);
		assertThat(columns("submission_requirements", null))
			.containsExactlyInAnyOrderElementsOf(ResultSetSealHash.SUBMISSION_REQUIREMENT_FIELDS);
	}

	// ---- 준비 ----

	private UUID attempt() {
		UUID attempt = setStore.startAttempt(revision, "structuring/v1",
			List.of(new InputRef("PARSE:" + prsA, FILE_A), new InputRef("PARSE:" + prsB, FILE_B)), T).runId();
		assertThat(setStore.markProcessing(attempt, "aistr-" + UUID.randomUUID(), T.plusSeconds(1))).isTrue();
		return attempt;
	}

	private static Rejected catchRejected(Runnable call) {
		try {
			call.run();
		} catch (Rejected e) {
			return e;
		}
		throw new AssertionError("Rejected가 나와야 합니다");
	}

	@Test
	void 자격_규칙_근거는_노드_자신의_DIRECT_EQUIVALENT_009만_중복없이_싣고_묶음_노드는_빈_목록이다() {
		UUID set = setStore.open(revision, null, normalizerSpec(), List.of());
		UUID group = IdGenerator.newId();
		UUID leafA = IdGenerator.newId();
		UUID leafB = IdGenerator.newId();
		setStore.storeRows(set, NoticeResultSetStore.ItemTable.ELIGIBILITY_RULE, List.of(
			rule(group, null, "g", 0, "LOGICAL", "AND"), rule(leafA, group, "a", 0, "CONDITION", null),
			rule(leafB, group, "b", 1, "CONDITION", null)));
		UUID s1 = span(prsA, "SYNA-p1-b1");
		UUID s2 = span(prsA, "SYNA-p1-b2");
		UUID s3 = span(prsB, jdbc.queryForObject("SELECT substring(span_key from position(':' in span_key) + 1) FROM evidence_span "
			+ "WHERE span_key LIKE ? ORDER BY span_key LIMIT 1", String.class, prsB + ":%"));
		setStore.storeEvidence(set, List.of(
			// 근거 있는 노드: DIRECT 2개
			ruleLink(leafA, "a", "DIRECT", s2), ruleLink(leafA, "a", "DIRECT", s1),
			// DIRECT와 EQUIVALENT가 같은 009를 가리킴 → 한 번만
			ruleLink(leafB, "b", "DIRECT", s3), ruleLink(leafB, "b", "EQUIVALENT", s3), ruleLink(leafB, "b", "EQUIVALENT", s1)));

		var evidence = coreTaskEvidenceSpans.ruleEvidenceSpanIds(List.of(group, leafA, leafB));

		// 묶음 노드는 자식 근거를 합치지 않는다
		assertThat(evidence.get(group)).isEmpty();
		assertThat(evidence.get(leafA)).containsExactlyElementsOf(sortedByText(s1, s2));
		assertThat(evidence.get(leafB)).containsExactlyElementsOf(sortedByText(s1, s3));
		assertThat(coreTaskEvidenceSpans.ruleEvidenceSpanIds(List.of())).isEmpty();
	}

	@Test
	void 분석_상세_조건은_연결된_근거가_모두_열람_가능할_때만_대표_근거의_인용문_쪽수_파일명을_준다() {
		UUID set = setStore.open(revision, null, normalizerSpec(), List.of());
		UUID group = IdGenerator.newId();
		UUID leafA = IdGenerator.newId();
		UUID leafB = IdGenerator.newId();
		setStore.storeRows(set, NoticeResultSetStore.ItemTable.ELIGIBILITY_RULE, List.of(
			rule(group, null, "g", 0, "LOGICAL", "AND"), rule(leafA, group, "a", 0, "CONDITION", null),
			rule(leafB, group, "b", 1, "CONDITION", null)));
		UUID s1 = span(prsA, "SYNA-p1-b1");
		UUID s2 = span(prsA, "SYNA-p1-b2");
		UUID s3 = span(prsB, jdbc.queryForObject("SELECT substring(span_key from position(':' in span_key) + 1) FROM evidence_span "
			+ "WHERE span_key LIKE ? ORDER BY span_key LIMIT 1", String.class, prsB + ":%"));
		setStore.storeEvidence(set, List.of(ruleLink(leafA, "a", "DIRECT", s2), ruleLink(leafA, "a", "EQUIVALENT", s1),
			ruleLink(leafB, "b", "DIRECT", s1), ruleLink(leafB, "b", "DIRECT", s3)));
		UUID notice = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id = ?", UUID.class, revision);

		var conditions = analysisNotices.detail(notice, revision).conditions();
		// 근거 없는 묶음 노드는 비운다
		assertThat(conditions.get(group).noticeEvidence()).isNull();
		assertThat(conditions.get(group).noticeEvidenceReadable()).isFalse();
		// 대표 근거 = 009 id 문자열 오름차순 첫째(분석 입력 순서와 같음)
		UUID representative = sortedByText(s1, s2).getFirst();
		Map<String, Object> expected = jdbc.queryForMap("SELECT quote_text, page_no FROM evidence_span WHERE id = ?", representative);
		assertThat(conditions.get(leafA).noticeEvidenceReadable()).isTrue();
		@SuppressWarnings("unchecked")
		Map<String, Object> evidenceA = (Map<String, Object>) conditions.get(leafA).noticeEvidence();
		assertThat(evidenceA)
			.containsEntry("evidenceId", representative).containsEntry("documentId", documentA)
			.containsEntry("quote", expected.get("quote_text")).containsEntry("page", expected.get("page_no"))
			.containsEntry("fileName", "제안요청서.pdf");
		assertThat(conditions.get(leafB).noticeEvidenceReadable()).isTrue();

		// 연결된 근거 중 하나라도 열람 불가(문서 삭제)면 그 조건은 근거를 주지 않는다
		jdbc.update("UPDATE document SET document_status = 'DELETED', deleted_at = now() WHERE id = ?", documentB);
		conditions = analysisNotices.detail(notice, revision).conditions();
		assertThat(conditions.get(leafB).noticeEvidence()).isNull();
		assertThat(conditions.get(leafB).noticeEvidenceReadable()).isFalse();
		assertThat(conditions.get(leafA).noticeEvidenceReadable()).isTrue();
	}

	private static List<UUID> sortedByText(UUID... ids) {
		List<UUID> list = new ArrayList<>(List.of(ids));
		list.sort(java.util.Comparator.comparing(UUID::toString));
		return list;
	}

	private static Map<String, Object> rule(UUID id, UUID parent, String itemId, int order, String kind, String op) {
		Map<String, Object> rule = new LinkedHashMap<>();
		rule.put("id", id);
		rule.put("parent_rule_id", parent);
		rule.put("item_id", itemId);
		rule.put("rule_kind", kind);
		rule.put("logical_operator", op);
		rule.put("rule_order", order);
		rule.put("title", itemId);
		rule.put("application_scope", "ALL");
		rule.put("is_mandatory", true);
		rule.put("review_required", false);
		rule.put("canonical_path", "/eligibilityTree/" + itemId);
		rule.put("subject_role", "ANY");
		return rule;
	}

	private static Link ruleLink(UUID rule, String itemId, String role, UUID span) {
		return new Link(IdGenerator.newId(), "ELIGIBILITY_RULE", rule, itemId, null, role, span, null);
	}

	private static Link link(UUID entity, String itemId, UUID span) {
		return new Link(IdGenerator.newId(), "REQUIREMENT", entity, itemId, null, "DIRECT", span, null);
	}

	private static SetSpec normalizerSpec() {
		return new SetSpec("BE2_NORMALIZER", "be2-1", "structuring-result/v1", Map.of(), null, null);
	}

	private UUID span(String prs, String blockId) {
		return jdbc.queryForObject("SELECT id FROM evidence_span WHERE span_key = ?", UUID.class, prs + ":" + blockId);
	}

	/** 식별·소속 칸을 빼고 부모 UUID 칸을 parent_item_id로 바꾼 칸 목록. */
	private List<String> columns(String table, String parentColumn) {
		return jdbc.queryForList("""
			SELECT column_name FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = ?
			""", String.class, table).stream()
			.filter(c -> !List.of("id", "created_at", "opportunity_revision_id", "result_set_id").contains(c))
			.map(c -> c.equals(parentColumn) ? "parent_item_id" : c).toList();
	}

	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26PS" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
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

	/** 결과 세트는 확정 버전에만: 파싱 저장 뒤 확정으로 둔다. */
	private void finalize(UUID rev) {
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(T.plusSeconds(60)), rev);
	}

	private UUID document(UUID rev, String sourceKey, String name, String file) {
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
			""", id, rev, sourceKey, name, object, file);
		return id;
	}

	/** 예시 응답이 가리키는 그 문서의 블록(근거 인용 = 블록 원문, 인용 없는 106 블록은 블록 ID를 원문으로)으로 파싱 저장. */
	private String parse(UUID rev, UUID doc, String file, String label) {
		UUID run = recorder.start(rev, doc, 1, file, "test-policy", T).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, T, T.plus(Duration.ofMinutes(1)))).isTrue();
		String prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseResultId", prs);
		parsed.put("fileSha256", file);
		parsed.put("documentStatus", "PARSED");
		parsed.put("coverage", Map.of("state", "COMPLETE", "missingUnits", List.of(), "reasons", List.of()));
		parsed.put("blocks", blocks(label));
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", job);
		envelope.put("file", Map.of("sha256", file, "detectedFormat", "PDF"));
		envelope.put("parsedDocument", parsed);
		byte[] raw = json.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		parseStore.accept(run, new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARSED, "COMPLETE", "a".repeat(64),
			"pipe-1", "b".repeat(64)), null);
		return prs;
	}

	private List<Map<String, Object>> blocks(String label) {
		JsonNode response = json.readTree(resource("02-final.response.json"));
		Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
		response.path("evidence").forEach(e -> {
			if (label.equals(e.path("documentId").asString())) {
				Map<String, Object> block = new LinkedHashMap<>();
				block.put("blockId", e.path("blockId").asString());
				block.put("kind", "TEXT");
				block.put("location", json.convertValue(e.path("location"), MAP));
				block.put("text", e.path("quote").asString());
				byId.putIfAbsent(e.path("blockId").asString(), block);
			}
		});
		response.path("submissionDocuments").path("lists").forEach(l -> {
			if (label.equals(l.path("documentId").asString())) {
				l.path("items").forEach(i -> i.path("blockIds").forEach(b -> byId.computeIfAbsent(b.asString(), id -> {
					Map<String, Object> block = new LinkedHashMap<>();
					block.put("blockId", id);
					block.put("kind", "TEXT");
					block.put("location", Map.of("block", id));
					block.put("text", id);
					return block;
				})));
			}
		});
		List<Map<String, Object>> blocks = new ArrayList<>(byId.values());
		for (int i = 0; i < blocks.size(); i++) {
			blocks.get(i).put("order", i + 1);
		}
		return blocks;
	}

	// ---- 02-final 예시를 이 공고·문서·P로 바꾼다 ----

	private PostprocessRequest request(boolean onlyA) {
		Map<String, Object> r = json.readValue(rewrite(resource("02-final.request.json")), MAP);
		if (onlyA) {
			((List<?>) r.get("requestedInputs")).removeIf(i -> !String.valueOf(((Map<?, ?>) i).get("inputKey")).equals("PARSE:" + prsA));
		}
		return json.convertValue(r, PostprocessRequest.class);
	}

	private Map<String, Object> response(boolean onlyA) {
		Map<String, Object> r = json.readValue(rewrite(resource("02-final.response.json")), MAP);
		if (onlyA) {
			((List<?>) r.get("inputOutcomes")).removeIf(o -> !String.valueOf(((Map<?, ?>) o).get("inputKey")).equals("PARSE:" + prsA));
		}
		r.put("resultId", PostprocessResponseValidator.resultId(r).toString());
		r.put("resultContentSha256", PostprocessResponseValidator.contentSha256(r));
		return r;
	}

	private String rewrite(String text) {
		return text.replace("prs-SYNA-1", prsA).replace("prs-SYNB-1", prsB)
			.replace("\"SYNA\"", "\"" + documentA + "\"").replace("\"SYNB\"", "\"" + documentB + "\"")
			.replace("\"nv-synthetic\"", "\"" + revision + "\"");
	}

	private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
	};

	private static String resource(String name) {
		try (InputStream in = PostprocessResultStoreTest.class.getResourceAsStream("/contract/postprocess-v1/" + name)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (java.io.IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
