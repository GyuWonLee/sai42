package a509.sai42.notice.fixedinput;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource.TaskAreaReason;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.fixedinput.NoticeFixedInput.Criterion;
import a509.sai42.notice.fixedinput.NoticeFixedInput.EvaluationGroup;
import a509.sai42.notice.structuring.NoticeAdoptionService;
import a509.sai42.notice.structuring.NoticeAdoptionService.InputAdoption;
import a509.sai42.notice.structuring.NoticeAdoptionService.InputItem;
import a509.sai42.notice.structuring.NoticeAdoptionService.Proof;
import a509.sai42.notice.structuring.NoticeAdoptionService.TaskItem;
import a509.sai42.notice.structuring.NoticeResultSetStore;
import a509.sai42.notice.structuring.NoticeResultSetStore.Area;
import a509.sai42.notice.structuring.NoticeResultSetStore.Input;
import a509.sai42.notice.structuring.NoticeResultSetStore.ItemTable;
import a509.sai42.notice.structuring.NoticeResultSetStore.Outcome;
import a509.sai42.notice.structuring.NoticeResultSetStore.Requirement;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.support.IntegrationTest;

/** DB-10 2단계: 채택 묶음이 고른 결과만, 영역별 명시 상태, 평가 묶음 합산, 신청 단위는 부모 채택. */
@IntegrationTest
class NoticeFixedInputServiceTest {

	private static final Instant T = Instant.parse("2026-11-07T02:00:00Z");

	@Autowired
	NoticeFixedInputService service;

	@Autowired
	a509.sai42.analysis.input.NoticeFixedInputSource port;

	@Autowired
	CoreTaskEvidenceSpans evidenceSpans;

	@Autowired
	a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource mapping;

	@Test
	void 조건_유형은_predicate_json의_ruleType_원문이고_없거나_문자열이_아니면_null이다() {
		var adapter = new NoticeFixedInputPortAdapter(service, null, null);
		assertThat(adapter.ruleType("{\"ruleType\":\"CONSORTIUM_CONDITION\",\"comparison\":{\"operator\":\"OTHER\"}}"))
			.isEqualTo("CONSORTIUM_CONDITION");
		assertThat(adapter.ruleType("{\"ruleType\":\"NEW_TYPE_FROM_AI\"}")).isEqualTo("NEW_TYPE_FROM_AI");
		// ruleType 없는 행(LOGICAL 노드 등)·문자열이 아닌 값·predicate_json 없음은 null
		assertThat(adapter.ruleType("{\"comparison\":{\"operator\":\"GTE\"}}")).isNull();
		assertThat(adapter.ruleType("{\"ruleType\":3}")).isNull();
		assertThat(adapter.ruleType("{\"ruleType\":null}")).isNull();
		assertThat(adapter.ruleType(null)).isNull();
	}

	@Test
	void BE3_포트는_채택_전_empty이고_채택_후_합의한_칸_대응으로_준다() {
		UUID bare = revision(opportunity("ANNOUNCEMENT"), null);
		assertThat(port.fixedInput(bare)).isEmpty();

		UUID parentRev = revision(opportunity("ANNOUNCEMENT"), null);
		Fixture f = adopt(parentRev, true);
		Instant published = Instant.parse("2026-11-03T01:00:00Z");
		Instant close = Instant.parse("2026-11-17T01:00:00Z");
		jdbc.update("UPDATE opportunity_revision SET notice_published_at = ? WHERE id = ?", Timestamp.from(published), parentRev);
		jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    ends_at, timezone_name, schedule_raw, interpretation_status)
			VALUES (?, ?, 'schedule/BID_CLOSE', 'bidClseDt', 'APPLICATION', ?, 'Asia/Seoul', '2026-11-17 10:00:00', 'SUCCEEDED')
			""", IdGenerator.newId(), parentRev, Timestamp.from(close));
		UUID unitRev = revision(opportunity("APPLICATION_UNIT"), parentRev);

		var input = port.fixedInput(unitRev).orElseThrow();
		// 010 비교 칸(BE3 11-11): 원문 그대로 + 그 행을 만든 R의 버전
		assertThat(input.eligibilityRules()).singleElement().satisfies(r -> {
			assertThat(r.comparison().path("operator").asString()).isEqualTo("GTE");
			assertThat(r.comparison().path("unit").asString()).isEqualTo("COUNT");
			assertThat(r.requiredValue().path("count").asInt()).isEqualTo(2);
			assertThat(r.resultSchemaVersion()).isEqualTo("structuring-result/v1");
			assertThat(r.processorVersion()).isEqualTo("be2-1");
			// 조건 유형(BE3 11-15): predicate_json.ruleType 원문 그대로(BE3가 모르는 값도 바꾸지 않음)
			assertThat(r.ruleType()).isEqualTo("PROJECT_EXPERIENCE");
		});
		// 날짜 4칸: 신청 단위는 부모 공고 버전 값, 000 차수라 두 게시일이 같다, 등록 마감 없음
		assertThat(input.dates()).isEqualTo(new a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates(
			published, published, null, close));
		// 이 표본 R에는 013이 없다(013 도입 전 R과 같음) → 과업 근거 상태 ADOPTION_HAS_NO_013 대상
		assertThat(evidenceSpans.adoptionHasRequirementEvidence(service.fixedInput(unitRev))).isFalse();

		assertThat(input.noticeVersionId()).isEqualTo(unitRev);
		assertThat(input.bundleId()).isEqualTo(f.bundle());
		assertThat(input.pointerSeq()).isEqualTo(1);
		assertThat(input.eligibilityArea().status())
			.isEqualTo(a509.sai42.analysis.input.NoticeFixedInputSource.AreaStatus.READY_DATA);
		assertThat(input.criteria()).hasSize(4);
		assertThat(input.stages()).extracting(s -> s.evaluationStage() + ":" + s.kind())
			.containsExactly("TECH:TECHNICAL", "PRICE:PRICE");
		assertThat(input.tasks()).singleElement().satisfies(t -> {
			assertThat(t.taskId()).isEqualTo(f.task());
			assertThat(t.purpose()).isEqualTo("플랫폼 구축");
			assertThat(t.scope()).isEqualTo("통합 플랫폼 구축");
		});
		assertThat(input.weights()).singleElement().satisfies(w -> {
			assertThat(w.taskId()).isEqualTo(f.task());
			assertThat(w.weight()).isEqualByComparingTo("1");
			assertThat(w.weightVersion()).isEqualTo(NoticeAdoptionService.EQUAL_WEIGHT_POLICY);
			assertThat(w.basis()).isEqualTo(NoticeAdoptionService.WEIGHT_MODE_EQUAL);
		});
		assertThat(NoticeFixedInputPortAdapter.kind("기술평가"))
			.isEqualTo(a509.sai42.analysis.input.NoticeFixedInputSource.StageKind.TECHNICAL);
		assertThat(NoticeFixedInputPortAdapter.kind(null))
			.isEqualTo(a509.sai42.analysis.input.NoticeFixedInputSource.StageKind.OTHER);
		assertThat(NoticeFixedInputPortAdapter.stage(null)).isEqualTo("UNSPECIFIED");
	}

	@Autowired
	a509.sai42.notice.query.NoticeBasicSummaryReader basicSummary;

	@Test
	void 공고_기본_요약은_채택된_핵심_과업_제목과_원문_계약_입찰_방식을_주고_품질_차단이면_과업을_싣지_않는다() {
		// 채택 전: 과업 없음, 원문 값만
		UUID bare = revision(opportunity("ANNOUNCEMENT"), null);
		Map<String, Object> bidInfo = Map.of("available", true, "contractMethodName", "제한경쟁", "bidMethodName", "전자입찰");
		assertThat(basicSummary.read(bare, bidInfo)).containsEntry("majorTasks", List.of())
			.containsEntry("contractMethod", "제한경쟁").containsEntry("submissionMethod", "전자입찰").containsEntry("purpose", null);

		// 채택 후: 고정 입력의 핵심 과업 제목과 같은 값
		UUID adopted = revision(opportunity("ANNOUNCEMENT"), null);
		adopt(adopted, true);
		assertThat(basicSummary.read(adopted, bidInfo)).containsEntry("majorTasks", List.of("플랫폼 구축"));
		assertThat(port.fixedInput(adopted).orElseThrow().tasks()).extracting(t -> t.purpose()).containsExactly("플랫폼 구축");
		// 원문이 없으면 계약·입찰 방식은 null
		assertThat(basicSummary.read(adopted, Map.of("available", false))).containsEntry("contractMethod", null)
			.containsEntry("submissionMethod", null);

		// 품질 차단(BLOCKED)이면 과업을 싣지 않는다
		jdbc.update("UPDATE opportunity_revision SET overall_status = 'BLOCKED' WHERE id = ?", adopted);
		assertThat(basicSummary.read(adopted, bidInfo)).containsEntry("majorTasks", List.of());
	}

	@Autowired
	a509.sai42.notice.query.NoticeOneLineSummaryReader oneLineSummary;

	@Test
	void 한_줄_요약은_현재_채택_OVERVIEW의_AI_DRAFT_한_줄_문장만_주고_품질_차단이면_주지_않는다() {
		UUID shown = revision(opportunity("ANNOUNCEMENT"), null);
		UUID summaryId = adoptWithSummary(shown, true, new a509.sai42.notice.structuring.ResultSummary("AI_DRAFT",
			"합성 데이터 플랫폼 구축", List.of("seg-v2:a:0"), "PENDING"));
		var summary = oneLineSummary.read(shown);
		assertThat(summary).isEqualTo(new a509.sai42.notice.query.NoticeViews.OneLineSummary(summaryId, shown, "합성 데이터 플랫폼 구축"));

		// OVERVIEW를 채택하지 않았으면 요약이 있어도 주지 않는다
		UUID notAdopted = revision(opportunity("ANNOUNCEMENT"), null);
		adoptWithSummary(notAdopted, false, new a509.sai42.notice.structuring.ResultSummary("AI_DRAFT", "보이면 안 됨", List.of(),
			"PENDING"));
		// AI_DRAFT가 아니면 주지 않는다
		UUID failed = revision(opportunity("ANNOUNCEMENT"), null);
		adoptWithSummary(failed, true, new a509.sai42.notice.structuring.ResultSummary("FAILED", null, List.of(), "PENDING"));
		// 줄바꿈은 응답에서만 공백으로 바꿔 준다(162 원문은 그대로, BE3 11-11)
		UUID multiline = revision(opportunity("ANNOUNCEMENT"), null);
		adoptWithSummary(multiline, true, new a509.sai42.notice.structuring.ResultSummary("AI_DRAFT", "첫 줄\n둘째 줄", List.of(),
			"PENDING"));
		// 채택 전이면 주지 않는다
		UUID bare = revision(opportunity("ANNOUNCEMENT"), null);

		assertThat(oneLineSummary.read(List.of(shown, notAdopted, failed, multiline, bare))).containsOnlyKeys(shown, multiline);
		assertThat(oneLineSummary.read(multiline).text()).isEqualTo("첫 줄 둘째 줄");
		assertThat(jdbc.queryForObject("SELECT summary_text FROM notice_result_summary WHERE opportunity_revision_id = ?",
			String.class, multiline)).isEqualTo("첫 줄\n둘째 줄");

		// 품질 차단(BLOCKED)이면 주지 않는다
		jdbc.update("UPDATE opportunity_revision SET overall_status = 'BLOCKED' WHERE id = ?", shown);
		assertThat(oneLineSummary.read(shown)).isNull();
	}

	/** OVERVIEW 영역이 있는 R(요약 포함)을 봉인하고 채택한다. adoptOverview가 false면 OVERVIEW는 채택하지 않는다. 요약 id. */
	private UUID adoptWithSummary(UUID revision, boolean adoptOverview, a509.sai42.notice.structuring.ResultSummary summary) {
		UUID set = store.open(revision, null, new SetSpec("BE2_NORMALIZER", "be2-1", "structuring-result/v1", Map.of(),
			null, null), List.of(new Input("BODY", "BODY", null, null, null, "fp", Map.of())));
		UUID task = IdGenerator.newId();
		store.storeItems(set, List.of(new Outcome("BODY", "PROCESSED", true, Map.of())),
			List.of(new Area("TASK", "SUCCEEDED", 1), new Area("OVERVIEW", "SUCCEEDED", 1)),
			List.of(new Requirement(task, null, "task/1", 0, "TASK", "플랫폼 구축", "통합 플랫폼 구축", false, "/tasks/0")));
		UUID summaryId = store.storeSummary(set, summary);
		store.seal(set, "c-" + set);
		List<String> areas = adoptOverview ? List.of("TASK", "OVERVIEW") : List.of("TASK");
		UUID s1 = adoption.inputSelection(revision, "select/v1", 1,
			List.of(new InputItem("BODY", "BODY", "fp", "REQUIRED", areas, null, null)));
		UUID s2 = adoption.reviewSnapshot(revision, s1, "agg/v1", true, 0, List.of(new InputAdoption("BODY", set, areas)),
			List.of(new Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 1))), Map.of());
		UUID s3 = adoption.coreTaskSelection(revision, s2, "task/v1",
			List.of(new TaskItem(task, set, "ADOPTED", "core-1", null, null, List.of())), 0, null);
		UUID bundle = adoption.bundle(revision, s2, s3, adoption.equalWeightPackage(revision, s3).orElse(null), "READY");
		adoption.adopt(revision, bundle, "SYSTEM", "test", "INITIAL", T);
		return summaryId;
	}

	@Test
	void BE3_포트는_묶음을_지정하면_포인터_이력에_있는_예전_묶음도_그_내용_그대로_준다() {
		UUID parentRev = revision(opportunity("ANNOUNCEMENT"), null);
		Fixture a = adopt(parentRev, true);
		UUID unitRev = revision(opportunity("APPLICATION_UNIT"), parentRev);
		String hashA = port.fixedInput(unitRev).orElseThrow().contentHash();
		// 재구조화로 새 R을 채택(B): 평가 영역을 채택하지 않은 묶음
		Fixture b = adopt(parentRev, false);
		assertThat(b.bundle()).isNotEqualTo(a.bundle());
		assertThat(port.fixedInput(unitRev).orElseThrow().pointerSeq()).isEqualTo(2);

		// 예전 묶음 A(세대 1): 현재가 B여도 분석 당시 내용 그대로, 반환값은 요청값
		var old = port.fixedInput(unitRev, a.bundle(), 1).orElseThrow();
		assertThat(old.noticeVersionId()).isEqualTo(unitRev);
		assertThat(old.bundleId()).isEqualTo(a.bundle());
		assertThat(old.pointerSeq()).isEqualTo(1);
		assertThat(old.contentHash()).isEqualTo(hashA);
		assertThat(old.criteria()).hasSize(4);
		assertThat(old.tasks()).singleElement().satisfies(t -> assertThat(t.taskId()).isEqualTo(a.task()));
		// 부모 버전으로 물어도 같다
		assertThat(port.fixedInput(parentRev, a.bundle(), 1).orElseThrow().contentHash()).isEqualTo(hashA);
		// 현재 묶음 B(세대 2)
		var current = port.fixedInput(unitRev, b.bundle(), 2).orElseThrow();
		assertThat(current.criteria()).isEmpty();
		assertThat(current.tasks()).singleElement().satisfies(t -> assertThat(t.taskId()).isEqualTo(b.task()));

		// A → B → A: 같은 묶음이 이력에 두 번 나오면 두 세대 모두 같은 내용
		adoption.adopt(parentRev, a.bundle(), "SYSTEM", "test", "REVERT", T);
		assertThat(port.fixedInput(unitRev).orElseThrow().pointerSeq()).isEqualTo(3);
		assertThat(port.fixedInput(unitRev, a.bundle(), 3).orElseThrow().contentHash()).isEqualTo(hashA);
		assertThat(port.fixedInput(unitRev, a.bundle(), 1).orElseThrow().pointerSeq()).isEqualTo(1);

		// 이력에 없는 조합, 다른 버전의 묶음, 없는 버전은 empty
		assertThat(port.fixedInput(unitRev, a.bundle(), 2)).isEmpty();
		assertThat(port.fixedInput(unitRev, b.bundle(), 1)).isEmpty();
		assertThat(port.fixedInput(unitRev, a.bundle(), 4)).isEmpty();
		UUID otherRev = revision(opportunity("ANNOUNCEMENT"), null);
		adopt(otherRev, true);
		assertThat(port.fixedInput(otherRev, a.bundle(), 1)).isEmpty();
		assertThat(port.fixedInput(IdGenerator.newId(), a.bundle(), 1)).isEmpty();
	}

	@Autowired
	NoticeAdoptionService adoption;

	@Autowired
	NoticeResultSetStore store;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 채택_전이면_모든_영역이_미준비이고_기존_행도_쓰지_않는다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), null);
		jdbc.update("""
			INSERT INTO eligibility_rule (id, opportunity_revision_id, item_id, rule_kind, rule_order, title,
			    application_scope, is_mandatory, review_required, canonical_path, subject_role)
			VALUES (?, ?, 'legacy', 'CONDITION', 0, '기존 행', 'ALL', true, false, '/legacy', 'ANY')
			""", IdGenerator.newId(), revision);

		NoticeFixedInput input = service.fixedInput(revision);

		assertThat(input.adoption()).isNull();
		assertThat(input.eligibility().reason()).isEqualTo("NO_ADOPTION");
		assertThat(List.of(input.eligibility(), input.evaluation(), input.tasks(), input.submissions()))
			.allSatisfy(a -> assertThat(a.status()).isEqualTo(NoticeFixedInput.NOT_READY));
		assertThat(input.eligibilityRules()).isEmpty();
		assertThat(input.evaluationCriteria()).isEmpty();
		assertThat(input.requirementVersionId()).isEqualTo(revision);
	}

	@Test
	void 채택된_결과만_영역별_상태와_평가_묶음_합산으로_돌려주고_신청_단위는_부모_채택을_따른다() {
		UUID parentRev = revision(opportunity("ANNOUNCEMENT"), null);
		Fixture f = adopt(parentRev, true);
		UUID unitRev = revision(opportunity("APPLICATION_UNIT"), parentRev);

		NoticeFixedInput input = service.fixedInput(unitRev);

		assertThat(input.noticeVersionId()).isEqualTo(unitRev);
		assertThat(input.requirementVersionId()).isEqualTo(parentRev);
		assertThat(input.adoption().bundleId()).isEqualTo(f.bundle);
		assertThat(input.adoption().pointerSeq()).isEqualTo(1);
		assertThat(input.eligibility().status()).isEqualTo(NoticeFixedInput.READY_DATA);
		assertThat(input.evaluation().status()).isEqualTo(NoticeFixedInput.READY_DATA);
		assertThat(input.tasks().status()).isEqualTo(NoticeFixedInput.READY_DATA);
		assertThat(input.submissions().status()).isEqualTo(NoticeFixedInput.EMPTY_CONFIRMED);
		assertThat(input.submissions().reason()).isEqualTo("NONE_FOUND");
		assertThat(input.eligibility().reason()).isNull();
		assertThat(input.requirementVersionNo()).isEqualTo(1);

		assertThat(input.eligibilityRules()).extracting(NoticeFixedInput.Rule::itemId).containsExactly("e1");
		assertThat(input.eligibilityRules().getFirst().predicateJson()).contains("PROJECT_EXPERIENCE");
		Map<String, Criterion> byItem = new LinkedHashMap<>();
		input.evaluationCriteria().forEach(c -> byItem.put(c.itemId(), c));
		assertThat(byItem).containsOnlyKeys("tech", "tech/1", "tech/2", "price");
		assertThat(byItem.get("tech").leaf()).isFalse();
		assertThat(byItem.get("tech/2").officialPoints()).isNull();
		assertThat(byItem.get("tech/2").scoringMethodText()).isNull();
		assertThat(byItem.get("tech/1").scoringMethodText()).isEqualTo("정성 평가");
		assertThat(input.evaluationGroups()).extracting(EvaluationGroup::stage).containsExactly("TECH", "PRICE");
		EvaluationGroup tech = input.evaluationGroups().getFirst();
		assertThat(tech.leafPointsSum()).isEqualByComparingTo("40");
		assertThat(tech.topLevelPointsSum()).isEqualByComparingTo("80");
		assertThat(tech.leafCount()).isEqualTo(2);
		assertThat(tech.unscoredLeafCount()).isEqualTo(1);
		assertThat(input.evaluationGroups().get(1).leafPointsSum()).isEqualByComparingTo("20");

		assertThat(input.coreTasks()).singleElement().satisfies(t -> {
			assertThat(t.requirementId()).isEqualTo(f.task);
			assertThat(t.coreTaskKey()).isEqualTo("core-1");
			assertThat(t.title()).isEqualTo("플랫폼 구축");
			assertThat(t.requiredness()).isEqualTo("CONDITIONAL");
			assertThat(t.requiredCondition()).isEqualTo("공동수급 시");
		});
		assertThat(input.weights()).singleElement().satisfies(w -> {
			assertThat(w.coreTaskKey()).isEqualTo("core-1");
			assertThat(w.weight()).isEqualByComparingTo(BigDecimal.ONE);
			assertThat(w.weightText()).isEqualTo("1");
			assertThat(w.sourceValue()).isNull();
		});
	}

	@Test
	void 채택하지_않은_영역은_미준비이고_목록을_비운다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), null);
		adopt(revision, false);

		NoticeFixedInput input = service.fixedInput(revision);

		assertThat(input.evaluation().status()).isEqualTo(NoticeFixedInput.NOT_READY);
		assertThat(input.evaluationCriteria()).isEmpty();
		assertThat(input.evaluationGroups()).isEmpty();
		assertThat(input.evaluation().reason()).isEqualTo("AREA_NOT_ADOPTED");
		assertThat(input.eligibility().status()).isEqualTo(NoticeFixedInput.READY_DATA);
	}

	@Test
	void 과업_0개는_원천_0건과_검수_확정과_미선정을_사유로_구분한다() {
		var EMPTY = AreaStatus.EMPTY_CONFIRMED;
		var NOT_READY = AreaStatus.NOT_READY;

		// 1. 원천 정상 0건 → EMPTY_CONFIRMED·NONE_FOUND(S3 없어도 됨)
		UUID none = revision(opportunity("ANNOUNCEMENT"), null);
		TaskFixture f0 = tasksOnly(none, 0);
		adoptTasks(none, f0, null);
		var a0 = port.fixedInput(none).orElseThrow().tasksArea();
		assertThat(a0.status()).isEqualTo(EMPTY);
		assertThat(a0.proofRef()).isEqualTo(f0.s2());
		assertThat(a0.reason()).isEqualTo(TaskAreaReason.NONE_FOUND);
		assertThat(a0.taskSelectionId()).isNull();

		// 2. 검수에서 핵심 과업 0개 확정(S3: 전부 사유 있는 EXCLUDED, 미해결 0) → EMPTY_CONFIRMED·S3 함께
		UUID confirmed = revision(opportunity("ANNOUNCEMENT"), null);
		TaskFixture f2 = tasksOnly(confirmed, 2);
		UUID s3 = adoption.coreTaskSelection(confirmed, f2.s2(), "task/v1", List.of(
			new TaskItem(f2.tasks().get(0), f2.set(), "EXCLUDED", null, null, "운영 지원 업무", List.of()),
			new TaskItem(f2.tasks().get(1), f2.set(), "EXCLUDED", null, null, "부대 업무", List.of())), 0, null);
		adoptTasks(confirmed, f2, s3);
		var a2 = port.fixedInput(confirmed).orElseThrow();
		assertThat(a2.tasksArea().status()).isEqualTo(EMPTY);
		assertThat(a2.tasksArea().proofRef()).isEqualTo(f2.s2());
		assertThat(a2.tasksArea().reason()).isEqualTo(TaskAreaReason.NO_CORE_TASKS_CONFIRMED);
		assertThat(a2.tasksArea().taskSelectionId()).isEqualTo(s3);
		assertThat(a2.tasks()).isEmpty();
		assertThat(a2.eligibilityArea().reason()).isNull();
		assertThat(service.fixedInput(confirmed).tasks().reason()).isEqualTo("NO_CORE_TASKS_CONFIRMED");

		// 3. S3 없음 → NOT_READY·CORE_TASKS_NOT_SELECTED
		UUID unselected = revision(opportunity("ANNOUNCEMENT"), null);
		adoptTasks(unselected, tasksOnly(unselected, 2), null);
		var a3 = port.fixedInput(unselected).orElseThrow().tasksArea();
		assertThat(a3.status()).isEqualTo(NOT_READY);
		assertThat(a3.reason()).isEqualTo(TaskAreaReason.CORE_TASKS_NOT_SELECTED);

		// 4. S3는 있으나 미해결이 남음 / 사유 없는 제외 / 일부 과업 누락 → 보류
		for (int variant = 0; variant < 3; variant++) {
			UUID partial = revision(opportunity("ANNOUNCEMENT"), null);
			TaskFixture fp = tasksOnly(partial, 2);
			List<TaskItem> items = variant == 2
				? List.of(new TaskItem(fp.tasks().get(0), fp.set(), "EXCLUDED", null, null, "제외", List.of()))
				: List.of(new TaskItem(fp.tasks().get(0), fp.set(), "EXCLUDED", null, null, "제외", List.of()),
				new TaskItem(fp.tasks().get(1), fp.set(), "EXCLUDED", null, null, variant == 1 ? null : "제외",
					List.of()));
			UUID sp = adoption.coreTaskSelection(partial, fp.s2(), "task/v1", items, variant == 0 ? 1 : 0, null);
			adoptTasks(partial, fp, sp);
			var ap = port.fixedInput(partial).orElseThrow().tasksArea();
			assertThat(ap.status()).as("variant %d", variant).isEqualTo(NOT_READY);
			assertThat(ap.reason()).isEqualTo(TaskAreaReason.CORE_TASKS_NOT_SELECTED);
			assertThat(ap.taskSelectionId()).isNull();
		}
	}

	@Test
	void 포트_영역_사유는_상태와_맞아야_하고_S3는_검수_확정_0건에만_둔다() {
		UUID proof = IdGenerator.newId();
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new a509.sai42.analysis.input.NoticeFixedInputSource.Area(
			AreaStatus.NOT_READY, null, TaskAreaReason.NONE_FOUND, null))
			.isInstanceOf(IllegalArgumentException.class);
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new a509.sai42.analysis.input.NoticeFixedInputSource.Area(
			AreaStatus.EMPTY_CONFIRMED, proof, TaskAreaReason.NO_CORE_TASKS_CONFIRMED, null))
			.isInstanceOf(IllegalArgumentException.class);
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> new a509.sai42.analysis.input.NoticeFixedInputSource.Area(
			AreaStatus.EMPTY_CONFIRMED, proof, TaskAreaReason.NONE_FOUND, IdGenerator.newId()))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(new a509.sai42.analysis.input.NoticeFixedInputSource.Area(AreaStatus.EMPTY_CONFIRMED, proof)
			.reason()).isNull();

		// 검수 확정 0건인데 S3가 없으면 원천 0건(NONE_FOUND)으로 바꾸지 않고 보류한다(리뷰)
		var confirmedWithoutS3 = NoticeFixedInputPortAdapter.taskArea(new NoticeFixedInput.Area("TASK",
			NoticeFixedInput.EMPTY_CONFIRMED, "SUCCEEDED", "NO_CORE_TASKS_CONFIRMED"), proof, true, null);
		assertThat(confirmedWithoutS3.status()).isEqualTo(AreaStatus.NOT_READY);
		assertThat(confirmedWithoutS3.reason()).isEqualTo(TaskAreaReason.CORE_TASKS_NOT_SELECTED);
		assertThat(NoticeFixedInputPortAdapter.taskArea(new NoticeFixedInput.Area("TASK", NoticeFixedInput.EMPTY_CONFIRMED,
			"SUCCEEDED", "NONE_FOUND"), proof, true, null).reason()).isEqualTo(TaskAreaReason.NONE_FOUND);
	}

	private record TaskFixture(UUID set, UUID s2, List<UUID> tasks) {
	}

	@Test
	void 검수_확정_0건은_산출물_011도_빠짐없이_사유_있는_제외여야_한다() {
		// AI 검토 R1: TASK 영역으로 채택한 R의 DELIVERABLE도 대상
		// 1. 과업은 사유 있게 제외했지만 산출물이 S3에서 빠짐 → 보류
		UUID missing = revision(opportunity("ANNOUNCEMENT"), null);
		TaskFixture fm = tasksWithTypes(missing, List.of("TASK", "DELIVERABLE"));
		UUID sm = adoption.coreTaskSelection(missing, fm.s2(), "task/v1",
			List.of(new TaskItem(fm.tasks().get(0), fm.set(), "EXCLUDED", null, null, "운영 지원", List.of())), 0, null);
		adoptTasks(missing, fm, sm);
		assertThat(port.fixedInput(missing).orElseThrow().tasksArea().reason())
			.isEqualTo(TaskAreaReason.CORE_TASKS_NOT_SELECTED);

		// 2. 산출물뿐이고 S3 항목이 0개 → 보류
		UUID onlyDeliverable = revision(opportunity("ANNOUNCEMENT"), null);
		TaskFixture fd = tasksWithTypes(onlyDeliverable, List.of("DELIVERABLE", "DELIVERABLE"));
		UUID sd = adoption.coreTaskSelection(onlyDeliverable, fd.s2(), "task/v1", List.of(), 0, null);
		adoptTasks(onlyDeliverable, fd, sd);
		assertThat(port.fixedInput(onlyDeliverable).orElseThrow().tasksArea().status()).isEqualTo(AreaStatus.NOT_READY);

		// 3. 산출물을 사유 없이 제외 → 보류
		UUID noReason = revision(opportunity("ANNOUNCEMENT"), null);
		TaskFixture fn = tasksWithTypes(noReason, List.of("TASK", "DELIVERABLE"));
		UUID sn = adoption.coreTaskSelection(noReason, fn.s2(), "task/v1", List.of(
			new TaskItem(fn.tasks().get(0), fn.set(), "EXCLUDED", null, null, "운영 지원", List.of()),
			new TaskItem(fn.tasks().get(1), fn.set(), "EXCLUDED", null, null, null, List.of())), 0, null);
		adoptTasks(noReason, fn, sn);
		assertThat(port.fixedInput(noReason).orElseThrow().tasksArea().status()).isEqualTo(AreaStatus.NOT_READY);

		// 4. 과업·산출물 모두 사유 있게 제외 → 검수 확정 0건
		UUID confirmed = revision(opportunity("ANNOUNCEMENT"), null);
		TaskFixture fc = tasksWithTypes(confirmed, List.of("TASK", "DELIVERABLE"));
		UUID sc = adoption.coreTaskSelection(confirmed, fc.s2(), "task/v1", List.of(
			new TaskItem(fc.tasks().get(0), fc.set(), "EXCLUDED", null, null, "운영 지원", List.of()),
			new TaskItem(fc.tasks().get(1), fc.set(), "EXCLUDED", null, null, "보고서 산출물", List.of())), 0, null);
		adoptTasks(confirmed, fc, sc);
		var area = port.fixedInput(confirmed).orElseThrow().tasksArea();
		assertThat(area.status()).isEqualTo(AreaStatus.EMPTY_CONFIRMED);
		assertThat(area.reason()).isEqualTo(TaskAreaReason.NO_CORE_TASKS_CONFIRMED);
		assertThat(area.taskSelectionId()).isEqualTo(sc);
	}

	/** 과업 영역만 채택(다른 영역은 정상 0건). */
	private TaskFixture tasksOnly(UUID revision, int taskCount) {
		return tasksWithTypes(revision, java.util.Collections.nCopies(taskCount, "TASK"));
	}

	/** 과업 영역만 채택, 011 유형(TASK·DELIVERABLE)을 지정. */
	private TaskFixture tasksWithTypes(UUID revision, List<String> types) {
		int taskCount = types.size();
		UUID set = store.open(revision, null, new SetSpec("BE2_NORMALIZER", "be2-1", "structuring-result/v1", Map.of(),
			null, null), List.of(new Input("BODY", "BODY", null, null, null, "fp", Map.of())));
		List<UUID> ids = new java.util.ArrayList<>();
		List<Requirement> reqs = new java.util.ArrayList<>();
		for (int i = 0; i < taskCount; i++) {
			UUID id = IdGenerator.newId();
			ids.add(id);
			reqs.add(new Requirement(id, null, "task/" + i, i, types.get(i), "과업 " + i, "내용 " + i, true,
				"/tasks/" + i));
		}
		store.storeItems(set, List.of(new Outcome("BODY", "PROCESSED", true, Map.of())),
			List.of(new Area("TASK", "SUCCEEDED", taskCount), new Area("ELIGIBILITY", "NOT_FOUND_IN_PROCESSED_INPUT", 0),
				new Area("EVALUATION", "NOT_FOUND_IN_PROCESSED_INPUT", 0)), reqs);
		store.seal(set, "c-" + set);
		List<String> areas = List.of("TASK", "ELIGIBILITY", "EVALUATION");
		UUID s1 = adoption.inputSelection(revision, "select/v1", 1,
			List.of(new InputItem("BODY", "BODY", "fp", "REQUIRED", areas, null, null)));
		UUID s2 = adoption.reviewSnapshot(revision, s1, "agg/v1", true, 0, List.of(new InputAdoption("BODY", set, areas)),
			List.of(new Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 1))), Map.of());
		return new TaskFixture(set, s2, ids);
	}

	private void adoptTasks(UUID revision, TaskFixture f, UUID s3) {
		UUID bundle = adoption.bundle(revision, f.s2(), s3, null, "NO_CORE_TASKS");
		adoption.adopt(revision, bundle, "SYSTEM", "test", "INITIAL", T);
	}

	@Test
	void 단계_라벨이_상위_그룹에만_있으면_하위_항목이_그_단계를_따르고_확인할_수_없으면_미지정이다() {
		// AI 02-final 표본 모양(012 원문 라벨 그대로): 기술평가 G0(70)만 TECHNICAL, 잎 I1·I2는 null,
		// 가격평가 G3(30)만 PRICE, 잎 I4는 null. 상위 그룹이 없는 기타 항목은 미지정으로 남는다
		UUID parentRev = revision(opportunity("ANNOUNCEMENT"), null);
		UUID g0 = IdGenerator.newId();
		UUID g3 = IdGenerator.newId();
		UUID i4 = IdGenerator.newId();
		adopt(parentRev, true, List.of(
			criterion(g0, null, "V-2/G0", 0, "기술평가", "70", null, "TECHNICAL"),
			criterion(IdGenerator.newId(), g0, "V-2/I1", 0, "사업 이해도", "30", null, null),
			criterion(IdGenerator.newId(), g0, "V-2/I2", 1, "수행 방법론", "40", null, null),
			criterion(g3, null, "V-2/G3", 1, "가격평가", "30", null, "PRICE"),
			criterion(i4, g3, "V-2/I4", 0, "입찰가격", "30", "산식", null),
			criterion(IdGenerator.newId(), null, "V-2/X", 2, "가점", "2", null, null)));

		NoticeFixedInput input = service.fixedInput(parentRev);

		Map<String, Criterion> byItem = new LinkedHashMap<>();
		input.evaluationCriteria().forEach(c -> byItem.put(c.itemId(), c));
		assertThat(byItem.get("V-2/I1").evaluationStage()).isEqualTo("TECHNICAL");
		assertThat(byItem.get("V-2/I2").evaluationStage()).isEqualTo("TECHNICAL");
		assertThat(byItem.get("V-2/I4").evaluationStage()).isEqualTo("PRICE");
		assertThat(byItem.get("V-2/X").evaluationStage()).isNull();
		Map<String, EvaluationGroup> groups = new LinkedHashMap<>();
		input.evaluationGroups().forEach(g -> groups.put(g.stage(), g));
		assertThat(groups).containsOnlyKeys("TECHNICAL", "PRICE", null);
		assertThat(groups.get("TECHNICAL").leafPointsSum()).isEqualByComparingTo("70");
		assertThat(groups.get("TECHNICAL").topLevelPointsSum()).isEqualByComparingTo("70");
		assertThat(groups.get("TECHNICAL").leafCount()).isEqualTo(2);
		assertThat(groups.get("PRICE").leafPointsSum()).isEqualByComparingTo("30");
		assertThat(groups.get(null).leafPointsSum()).isEqualByComparingTo("2");
		// 012에는 원문 라벨 그대로(하위 항목은 null)
		assertThat(jdbc.queryForObject("SELECT evaluation_stage FROM evaluation_criterion WHERE id = ?", String.class, i4))
			.isNull();

		// BE3 포트: 하위 항목이 가격평가 묶음으로 분류된다(가격평가 보류 분기 대상)
		var fixed = this.port.fixedInput(parentRev).orElseThrow();
		assertThat(fixed.criteria()).filteredOn(c -> c.criterionId().equals(i4)).singleElement()
			.satisfies(c -> assertThat(c.evaluationStage()).isEqualTo("PRICE"));
		assertThat(fixed.stages()).filteredOn(s -> "PRICE".equals(s.evaluationStage())).singleElement().satisfies(s -> {
			assertThat(s.kind()).isEqualTo(a509.sai42.analysis.input.NoticeFixedInputSource.StageKind.PRICE);
			assertThat(s.leafPointsSum()).isEqualByComparingTo("30");
		});
	}

	// ---- 도우미 ----

	@Autowired
	a509.sai42.notice.structuring.CoreTaskAutoSelection coreTaskAuto;

	@Test
	void 임시_자동_규칙은_TASK가_없거나_근거_없는_과업이_있으면_선택을_만들지_않고_같은_문구는_합쳐_센다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), null);
		// 산출물만 있는 R: "핵심 과업 없음"을 자동으로 확정하지 않는다
		UUID onlyDeliverable = store.open(revision, null, new SetSpec("BE2_NORMALIZER", "be2-1", "structuring-result/v1",
			Map.of(), null, null), List.of(new Input("BODY", "BODY", null, null, null, "fp-d", Map.of())));
		store.storeItems(onlyDeliverable, List.of(new Outcome("BODY", "PROCESSED", true, Map.of())),
			List.of(new Area("TASK", "SUCCEEDED", 1)),
			List.of(new Requirement(IdGenerator.newId(), null, "d/1", 0, "DELIVERABLE", "최종 보고서", "최종 보고서 제출", false,
				"/deliverables/0", "MANDATORY", null)));
		store.seal(onlyDeliverable, "c-" + onlyDeliverable);
		UUID reviewD = taskReview(revision, "BODY", "fp-d", onlyDeliverable);
		var none = coreTaskAuto.select(revision, reviewD, onlyDeliverable);
		assertThat(none.status()).isEqualTo(a509.sai42.notice.structuring.CoreTaskAutoSelection.Status.NO_TASK_ITEMS);
		assertThat(none.excludedCount()).isEqualTo(1);
		assertThat(none.taskSelectionId()).isNull();

		// 같은 문구의 TASK 둘 + 다른 TASK 하나, 근거(013) 없음: 과업 키는 2개로 세지만 근거 0건이라 선택을 만들지 않는다
		UUID noEvidence = store.open(revision, null, new SetSpec("BE2_NORMALIZER", "be2-2", "structuring-result/v1",
			Map.of(), null, null), List.of(new Input("BODY2", "BODY", null, null, null, "fp-t", Map.of())));
		store.storeItems(noEvidence, List.of(new Outcome("BODY2", "PROCESSED", true, Map.of())),
			List.of(new Area("TASK", "SUCCEEDED", 3)),
			List.of(new Requirement(IdGenerator.newId(), null, "t/1", 0, "TASK", "플랫폼 구축", "통합 플랫폼 구축", false, "/tasks/0",
					"MANDATORY", null),
				new Requirement(IdGenerator.newId(), null, "t/2", 1, "TASK", " 플랫폼\u00A0 구축\u3000", "통합\u00A0플랫폼   구축", false, "/tasks/1",
					"MANDATORY", null),
				new Requirement(IdGenerator.newId(), null, "t/3", 2, "TASK", "운영 교육", "운영자 교육", false, "/tasks/2",
					"MANDATORY", null)));
		store.seal(noEvidence, "c-" + noEvidence);
		UUID reviewT = taskReview(revision, "BODY2", "fp-t", noEvidence);
		var held = coreTaskAuto.select(revision, reviewT, noEvidence);
		assertThat(held.status()).isEqualTo(a509.sai42.notice.structuring.CoreTaskAutoSelection.Status.TASK_EVIDENCE_EMPTY);
		assertThat(held.coreTaskCount()).isEqualTo(2);
		assertThat(held.mergedCount()).isEqualTo(1);
		assertThat(held.taskSelectionId()).isNull();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_core_task_selection WHERE opportunity_revision_id = ?",
			Integer.class, revision)).isZero();

		// 단일 R 규칙(BE3 리뷰): 넘긴 S2가 이 R 하나만을 TASK로 채택했을 때만 진행한다
		var mismatch = a509.sai42.notice.structuring.CoreTaskAutoSelection.Status.TASK_SCOPE_MISMATCH;
		// S2가 없음
		assertThat(coreTaskAuto.select(revision, UUID.randomUUID(), noEvidence).status()).isEqualTo(mismatch);
		// S2가 TASK로 채택한 R이 다른 R
		assertThat(coreTaskAuto.select(revision, reviewD, noEvidence).status()).isEqualTo(mismatch);
		// 다른 공고 버전의 S2
		assertThat(coreTaskAuto.select(revision(opportunity("ANNOUNCEMENT"), null), reviewT, noEvidence).status())
			.isEqualTo(mismatch);
		// S2가 TASK로 채택한 R이 둘(일부 과업만 선택되는 일을 막는다)
		UUID both = adoption.inputSelection(revision, "select/v1", 2, List.of(
			new InputItem("BODY", "BODY", "fp-d", "REQUIRED", List.of("TASK"), null, null),
			new InputItem("BODY2", "BODY", "fp-t", "REQUIRED", List.of("TASK"), null, null)));
		UUID reviewBoth = adoption.reviewSnapshot(revision, both, "agg/v1", true, 0, List.of(
				new InputAdoption("BODY", onlyDeliverable, List.of("TASK")),
				new InputAdoption("BODY2", noEvidence, List.of("TASK"))),
			List.of(new Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 2))), Map.of());
		assertThat(coreTaskAuto.select(revision, reviewBoth, noEvidence).status()).isEqualTo(mismatch);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_core_task_selection WHERE opportunity_revision_id = ?",
			Integer.class, revision)).isZero();
	}

	/** 입력 하나를 R 하나의 TASK 영역으로 채택한 S1·S2. */
	private UUID taskReview(UUID revision, String inputKey, String fingerprint, UUID set) {
		UUID s1 = adoption.inputSelection(revision, "select/v1", 1,
			List.of(new InputItem(inputKey, "BODY", fingerprint, "REQUIRED", List.of("TASK"), null, null)));
		return adoption.reviewSnapshot(revision, s1, "agg/v1", true, 0, List.of(new InputAdoption(inputKey, set, List.of("TASK"))),
			List.of(new Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 1))), Map.of());
	}

	private record Fixture(UUID set, UUID task, UUID bundle) {
	}

	@Test
	void reviewedEvaluationProseWithoutCriteriaIsConfirmedEmptyForBe3() {
		UUID rev = revision(opportunity("ANNOUNCEMENT"), null);
		adopt(rev, true, List.of(), Map.of());
		var input = port.fixedInput(rev).orElseThrow();
		assertThat(input.criteriaArea().status()).isEqualTo(AreaStatus.EMPTY_CONFIRMED);
		assertThat(input.criteriaArea().proofRef()).isNotNull();
		assertThat(input.criteria()).isEmpty();
		assertThat(input.notReadyAreas()).doesNotContain("criteria");
		assertThat(service.fixedInput(rev).evaluation().reason()).isEqualTo("EVALUATION_POINTS_NOT_FOUND");
	}

	@Test
	void emptyCriteriaWithoutMatchingAutomaticProofRemainHeld() {
		UUID rev = revision(opportunity("ANNOUNCEMENT"), null);
		adopt(rev, true, List.of());
		assertThat(port.fixedInput(rev).orElseThrow().notReadyAreas()).contains("criteria");
	}

	@Test
	void failedPointParsingCannotBecomeConfirmedEmpty() {
		UUID rev = revision(opportunity("ANNOUNCEMENT"), null);
		adopt(rev, true, List.of(), Map.of("EVALUATION", List.of("EVALUATION_POINTS_UNPARSED")));
		assertThat(port.fixedInput(rev).orElseThrow().notReadyAreas()).contains("criteria");
	}

	@Test
	void evaluationAdoptedWithUnconfirmedPointsIsPassedAsConfirmedEmptyWithReviewProof() {
		// BE3 11-16 안 가: 배점 합이 100이 아니면 BE3가 분석 전체를 보류하므로, 배점 미확인 채택 평가는 항목 0건 확정으로 넘긴다
		UUID rev = revision(opportunity("ANNOUNCEMENT"), null);
		UUID tech = IdGenerator.newId();
		Fixture f = adopt(rev, true, List.of(
				criterion(tech, null, "tech", 0, "기술평가", null, null, "TECH"),
				criterion(IdGenerator.newId(), tech, "tech/1", 0, "사업 이해도", null, "정성 평가", "TECH")),
			Map.of("EVALUATION", List.of("EVALUATION_POINTS_UNPARSED")), true);
		var input = port.fixedInput(rev).orElseThrow();
		assertThat(input.criteriaArea().status()).isEqualTo(AreaStatus.EMPTY_CONFIRMED);
		assertThat(input.criteriaArea().proofRef()).isEqualTo(jdbc.queryForObject(
			"SELECT review_snapshot_id FROM notice_adoption_bundle WHERE id = ?", UUID.class, f.bundle()));
		assertThat(input.criteria()).isEmpty();
		assertThat(input.notReadyAreas()).doesNotContain("criteria");
		assertThat(service.fixedInput(rev).evaluation().reason())
			.isEqualTo(NoticeFixedInputService.EVALUATION_POINTS_UNCONFIRMED);
		assertThat(service.fixedInput(rev).evaluationCriteria()).isEmpty();
	}

	@Test
	void unadoptedEvaluationRemainsHeldEvenWithAutomaticProof() {
		UUID rev = revision(opportunity("ANNOUNCEMENT"), null);
		adopt(rev, false, List.of(), Map.of());
		assertThat(port.fixedInput(rev).orElseThrow().notReadyAreas()).contains("criteria");
	}

	private Fixture adopt(UUID revision, boolean adoptEvaluation) {
		UUID tech = IdGenerator.newId();
		return adopt(revision, adoptEvaluation, List.of(
			criterion(tech, null, "tech", 0, "기술평가", "80", null, "TECH"),
			criterion(IdGenerator.newId(), tech, "tech/1", 0, "사업 이해도", "40", "정성 평가", "TECH"),
			criterion(IdGenerator.newId(), tech, "tech/2", 1, "적격 여부", null, null, "TECH"),
			criterion(IdGenerator.newId(), null, "price", 1, "가격평가", "20", "산식", "PRICE")));
	}

	private Fixture adopt(UUID revision, boolean adoptEvaluation, List<Map<String, Object>> criteria) {
		return adopt(revision, adoptEvaluation, criteria, null);
	}

	private Fixture adopt(UUID revision, boolean adoptEvaluation, List<Map<String, Object>> criteria,
		Map<String, Object> areaBlocks) {
		return adopt(revision, adoptEvaluation, criteria, areaBlocks, false);
	}

	private Fixture adopt(UUID revision, boolean adoptEvaluation, List<Map<String, Object>> criteria,
		Map<String, Object> areaBlocks, boolean pointsUnconfirmed) {
		UUID run = null;
		if (areaBlocks != null) {
			run = store.startAttempt(revision, "structuring/v2",
				List.of(new NoticeResultSetStore.InputRef("BODY", "fp")), T).runId();
			store.markProcessing(run, "job-" + run, T);
		}
		UUID set = store.open(revision, run, new SetSpec(run == null ? "BE2_NORMALIZER" : "AI_STRUCTURING",
			"be2-1", "structuring-result/v1", Map.of(), run == null ? null : "res-" + run,
			run == null ? null : "a".repeat(64)), List.of(new Input("BODY", "BODY", null, null, null, "fp", Map.of())));
		UUID task = IdGenerator.newId();
		store.storeItems(set, List.of(new Outcome("BODY", "PROCESSED", true, Map.of())),
			List.of(new Area("TASK", "SUCCEEDED", 1), new Area("ELIGIBILITY", "SUCCEEDED", 1),
				new Area("EVALUATION", "SUCCEEDED", 4), new Area("BID_SUBMISSION", "NOT_FOUND_IN_PROCESSED_INPUT", 0)),
			List.of(new Requirement(task, null, "task/1", 0, "TASK", "플랫폼 구축", "통합 플랫폼 구축", false, "/tasks/0",
				"CONDITIONAL", "공동수급 시")));
		// 규칙 분류는 predicate_json.ruleType에 둔다(구조화 매핑표 11-06)
		Map<String, Object> rule = new LinkedHashMap<>();
		rule.put("id", IdGenerator.newId());
		rule.put("item_id", "e1");
		rule.put("rule_kind", "CONDITION");
		rule.put("rule_order", 0);
		rule.put("title", "유사 실적");
		rule.put("predicate_json", Map.of("ruleType", "PROJECT_EXPERIENCE",
			"comparison", Map.of("subject", "PERFORMANCE", "operator", "GTE", "unit", "COUNT")));
		rule.put("required_value_json", Map.of("count", 2));
		rule.put("application_scope", "ALL");
		rule.put("is_mandatory", true);
		rule.put("review_required", false);
		rule.put("canonical_path", "/eligibilityTree/e1");
		rule.put("subject_role", "ANY");
		store.storeRows(set, ItemTable.ELIGIBILITY_RULE, List.of(rule));
		store.storeRows(set, ItemTable.EVALUATION_CRITERION, criteria);
		if (run == null) store.seal(set, "c-" + set);
		else store.seal(set, "c-" + set, a509.sai42.notice.structuring.ResultSetSealHash.SCHEMA);
		List<String> areas = adoptEvaluation ? List.of("TASK", "ELIGIBILITY", "EVALUATION", "BID_SUBMISSION")
			: List.of("TASK", "ELIGIBILITY", "BID_SUBMISSION");
		List<InputItem> inputs = List.of(new InputItem("BODY", "BODY", "fp", "REQUIRED", areas, null, null));
		UUID s1 = adoption.inputSelection(revision, "select/v1", 1, inputs);
		Map<String, Object> proofJson = new LinkedHashMap<>();
		if (areaBlocks != null) {
			proofJson.putAll(Map.of("rule", a509.sai42.notice.structuring.ReviewAggregationAutoRule.POLICY_VERSION,
				"resultSetId", set.toString(), "processingRunId", run.toString(),
				"adoptedAreas", areas, "areaBlocks", areaBlocks, "notAdopted", Map.of()));
			if (pointsUnconfirmed) {
				proofJson.put("evaluationPointsUnconfirmed", true);
			}
		}
		Proof proof = areaBlocks == null
			? new Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 1))
			: new Proof("REQUIRED_INPUTS_COMPLETE", "PASSED", proofJson);
		UUID s2 = adoption.reviewSnapshot(revision, s1, areaBlocks == null ? "agg/v1" : a509.sai42.notice.structuring.ReviewAggregationAutoRule.POLICY_VERSION, true, 0,
			List.of(new InputAdoption("BODY", set, areas)), List.of(proof), Map.of());
		UUID s3 = adoption.coreTaskSelection(revision, s2, "task/v1",
			List.of(new TaskItem(task, set, "ADOPTED", "core-1", null, null, List.of())), 0, null);
		UUID s4 = adoption.equalWeightPackage(revision, s3).orElseThrow();
		UUID bundle = adoption.bundle(revision, s2, s3, s4, "READY");
		adoption.adopt(revision, bundle, "SYSTEM", "test", "INITIAL", T);
		return new Fixture(set, task, bundle);
	}

	private static Map<String, Object> criterion(UUID id, UUID parent, String itemId, int order, String title,
		String points, String method, String stage) {
		Map<String, Object> row = new LinkedHashMap<>();
		row.put("id", id);
		row.put("parent_criterion_id", parent);
		row.put("item_id", itemId);
		row.put("criterion_order", order);
		row.put("title", title);
		row.put("official_points", points == null ? null : new BigDecimal(points));
		row.put("scoring_method_text", method);
		row.put("evaluation_stage", stage);
		row.put("canonical_path", "/evaluationPoints/" + itemId);
		return row;
	}

	private UUID opportunity(String unitType) {
		UUID id = IdGenerator.newId();
		String key = "R26FI" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), unitType, key,
			"APPLICATION_UNIT".equals(unitType) ? "1" : "");
		return id;
	}

	private UUID revision(UUID opportunity, UUID parent) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, parent_opportunity_revision_id, revision_no,
			    source_notice_order, notice_title, schema_version, structure_version, input_hash, canonical_hash,
			    canonical_payload, input_source_refs_json, input_components_json, quality_state_json, overall_status,
			    current_transition_seq, history_completeness, revision_status, finalized_at)
			VALUES (?, ?, ?, 1, '000', '고정 입력', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, parent, "in-" + id, "cn-" + id, Timestamp.from(T));
		return id;
	}
}
