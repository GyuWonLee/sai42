package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.quality.NoticeQualityPolicy;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.quality.QualityTransitionService.Actor;
import a509.sai42.notice.quality.QualityTransitionService.Reason;
import a509.sai42.notice.review.NoticeAutoApprovalService;
import a509.sai42.notice.structuring.NoticeResultSetStore.Area;
import a509.sai42.notice.structuring.NoticeResultSetStore.Input;
import a509.sai42.notice.structuring.NoticeResultSetStore.InputRef;
import a509.sai42.notice.structuring.NoticeResultSetStore.Outcome;
import a509.sai42.notice.structuring.NoticeResultSetStore.Requirement;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.notice.structuring.NoticeStructuringAdoptionStep.Result;
import a509.sai42.notice.structuring.NoticeStructuringAdoptionStep.Status;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 뒤 구간(S2 → S3 → S4 → 묶음 → 채택 → 채택 뒤 품질 처리)을 실제 DB로 확인한다.
 */
@IntegrationTest
class NoticeStructuringAdoptionStepTest {

	private static final Instant T = Instant.parse("2026-11-10T00:00:00Z");
	private static final String FILE = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";

	@Autowired
	NoticeStructuringAdoptionStep step;

	@Autowired
	NoticeStructuringHoldQuery holds;

	@Autowired
	NoticeStructuringCallStore calls;

	@Autowired
	NoticeResultAreaStatusQuery areaStatus;

	@Autowired
	a509.sai42.notice.fixedinput.NoticeFixedInputPortAdapter fixedInputs;

	@Autowired
	InputSelectionAutoRule s1Rule;

	@Autowired
	NoticeResultSetStore store;

	@Autowired
	NoticeParseResultStore parseStore;

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	QualityTransitionService transitions;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JsonMapper jsonMapper;

	private record Attempt(UUID revision, UUID s1, UUID run, UUID lease, UUID set) {
	}

	@Test
	void 세_영역과_근거_있는_과업이_있으면_채택하고_시도를_끝낸_뒤_채택_뒤_품질_처리를_부른다() throws Exception {
		Attempt a = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1), new Area("EVALUATION", "SUCCEEDED", 1),
			new Area("TASK", "SUCCEEDED", 1)), "TASK");

		Result result = step.finish(a.revision(), a.run(), a.lease(), a.s1(), a.set(), finalResponse());

		assertThat(result.status()).isEqualTo(Status.ADOPTED);
		assertThat(result.pointerSeq()).isEqualTo(1L);
		assertThat(jdbc.queryForObject("SELECT adoption_bundle_id FROM notice_adoption_pointer WHERE opportunity_revision_id = ?",
			UUID.class, a.revision())).isEqualTo(result.bundleId());
		assertThat(jdbc.queryForMap("SELECT run_status, error_code FROM processing_run WHERE id = ?", a.run()))
			.containsEntry("run_status", "SUCCEEDED").containsEntry("error_code", null);
		assertThat(jdbc.queryForMap("""
			SELECT actor_type, actor_ref, reason_code FROM notice_adoption_pointer_history WHERE opportunity_revision_id = ?""",
			a.revision())).containsEntry("actor_type", "SYSTEM")
			.containsEntry("actor_ref", NoticeStructuringAdoptionStep.RULE_VERSION)
			.containsEntry("reason_code", NoticeStructuringAdoptionStep.ADOPTION_REASON);
		// 시험 문맥은 자동 승인 스위치가 꺼져 있다: 단계 완료만 남긴다
		assertThat(result.afterAdoption().approval()).isEqualTo(NoticeAutoApprovalService.Approval.DISABLED);
		assertThat(result.afterAdoption().stagesMarked()).isTrue();
		// BE3 포트에 채택 규칙 버전이 그대로 간다(BE3)
		var fixed = fixedInputs.fixedInput(a.revision()).orElseThrow();
		assertThat(fixed.ruleVersions()).isEqualTo(new a509.sai42.analysis.input.NoticeFixedInputSource.RuleVersions(
			InputSelectionAutoRule.POLICY_VERSION, ReviewAggregationAutoRule.POLICY_VERSION, CoreTaskAutoSelection.POLICY_VERSION,
			NoticeAdoptionService.EQUAL_WEIGHT_POLICY));
	}

	@Test
	void 다시_구조화는_지정_목록에서_채택_뒤_새_재시도_승인이_있을_때만_한_번_고르고_전체_모드는_채택된_공고를_고르지_않는다() throws Exception {
		Attempt a = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1), new Area("EVALUATION", "SUCCEEDED", 1),
			new Area("TASK", "SUCCEEDED", 1)), "TASK");
		paidModelCall(a);
		assertThat(step.finish(a.revision(), a.run(), a.lease(), a.s1(), a.set(), finalResponse()).status())
			.isEqualTo(Status.ADOPTED);
		List<UUID> only = List.of(a.revision());
		// 승인 없이는 채택된 공고를 다시 고르지 않는다
		assertThat(targets.next(100_000, only)).isEmpty();

		UUID operator = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password','OPERATOR','ACTIVE',now())
			""", operator, operator + "@example.test");
		jdbc.queryForObject("SELECT fn_be2_approve_structuring_retry(?, ?, ?)", UUID.class, a.revision(), operator,
			"AI 과업 추출 수정 뒤 다시 구조화");

		// 지정 목록에서만 다시 고르고, 전체 모드는 그대로 뺀다
		assertThat(targets.next(100_000, only)).extracting(NoticeStructuringTargetQuery.Target::revisionId)
			.containsExactly(a.revision());
		assertThat(targets.next(100_000).stream().map(NoticeStructuringTargetQuery.Target::revisionId))
			.doesNotContain(a.revision());

		// 새 시도가 승인을 소모하면, 시도가 끝난 뒤에도 다시 고르지 않는다(한 번 승인에 한 번)
		var again = store.startAttempt(a.revision(), "structuring/v2", List.of(), T);
		assertThat(targets.next(100_000, only)).isEmpty();
		store.finishAttempt(again.runId(), "FAILED", T, "AREA_NOT_ADOPTED:TASK", null);
		assertThat(targets.next(100_000, only)).isEmpty();
		// 보류로 끝나도 기존 채택은 그대로다
		assertThat(jdbc.queryForObject("SELECT pointer_seq FROM notice_adoption_pointer WHERE opportunity_revision_id = ?",
			Long.class, a.revision())).isEqualTo(1L);
	}

	@Test
	void 필수_영역이_빠지거나_과업_항목이_없으면_채택하지_않고_사유로_시도를_끝낸다() throws Exception {
		Map<String, Integer> before = holds.counts();

		Attempt noEvaluation = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1),
			new Area("EVALUATION", "SUCCEEDED", 0), new Area("TASK", "SUCCEEDED", 1)), "TASK");
		// 실제처럼 이 시도에서 유료 모델 호출이 응답까지 받은 상태
		paidModelCall(noEvaluation);
		Result held = step.finish(noEvaluation.revision(), noEvaluation.run(), noEvaluation.lease(), noEvaluation.s1(), noEvaluation.set(),
			finalResponse());
		assertThat(held.status()).isEqualTo(Status.HELD);
		assertThat(held.holdReason()).isEqualTo("AREA_NOT_ADOPTED:EVALUATION");
		assertThat(jdbc.queryForMap("SELECT run_status, error_code FROM processing_run WHERE id = ?", noEvaluation.run()))
			.containsEntry("run_status", "FAILED").containsEntry("error_code", "AREA_NOT_ADOPTED:EVALUATION");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_adoption_pointer WHERE opportunity_revision_id = ?",
			Integer.class, noEvaluation.revision())).isZero();

		// 명시적 정상 0건(NOT_FOUND·항목 0)인 평가 영역은 채택된다(11-11 결정) → 묶음까지 간다
		Attempt explicitZero = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1),
			new Area("EVALUATION", "NOT_FOUND_IN_PROCESSED_INPUT", 0), new Area("TASK", "SUCCEEDED", 1)), "TASK");
		assertThat(step.finish(explicitZero.revision(), explicitZero.run(), explicitZero.lease(), explicitZero.s1(),
			explicitZero.set(), finalResponse()).status()).isEqualTo(Status.ADOPTED);

		// 과업 영역은 있지만 TASK 항목 0개(산출물만)
		Attempt noTask = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1), new Area("EVALUATION", "SUCCEEDED", 1),
			new Area("TASK", "SUCCEEDED", 1)), "DELIVERABLE");
		assertThat(step.finish(noTask.revision(), noTask.run(), noTask.lease(), noTask.s1(), noTask.set(), finalResponse()).holdReason())
			.isEqualTo(NoticeStructuringAdoptionStep.CORE_TASKS_NOT_SELECTED);

		// 보류 사유별 건수: 유료 호출 뒤 보류는 승인 필요 + 사유, 유료 호출 없는 보류는 시도 실패 사유
		Map<String, Integer> after = holds.counts();
		assertThat(after.getOrDefault("RETRY_APPROVAL_REQUIRED:AREA_NOT_ADOPTED:EVALUATION", 0)
			- before.getOrDefault("RETRY_APPROVAL_REQUIRED:AREA_NOT_ADOPTED:EVALUATION", 0)).isEqualTo(1);
		assertThat(after.getOrDefault("ATTEMPT_FAILED:CORE_TASKS_NOT_SELECTED", 0)
			- before.getOrDefault("ATTEMPT_FAILED:CORE_TASKS_NOT_SELECTED", 0)).isEqualTo(1);
	}

	@Test
	void 시도_중_문서가_늘었으면_옛_S1로_채택하지_않고_임대가_다르면_아무것도_남기지_않는다() throws Exception {
		Attempt stale = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1), new Area("EVALUATION", "SUCCEEDED", 1),
			new Area("TASK", "SUCCEEDED", 1)), "TASK");
		// 시도 중에 새 문서가 들어와 파싱까지 끝남 → 지금 문서로 고르면 S1이 달라진다
		parse(stale.revision(), document(stale.revision()));
		assertThat(step.finish(stale.revision(), stale.run(), stale.lease(), stale.s1(), stale.set(), finalResponse())
			.holdReason()).isEqualTo(InputSelectionAutoRule.INPUT_SELECTION_STALE);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_adoption_pointer WHERE opportunity_revision_id = ?",
			Integer.class, stale.revision())).isZero();

		Attempt other = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1), new Area("EVALUATION", "SUCCEEDED", 1),
			new Area("TASK", "SUCCEEDED", 1)), "TASK");
		assertThatThrownBy(() -> step.finish(other.revision(), other.run(), UUID.randomUUID(), other.s1(), other.set(),
			finalResponse())).isInstanceOf(NoticeStructuringAdoptionStep.LeaseLost.class);
		assertThat(jdbc.queryForObject("SELECT run_status FROM processing_run WHERE id = ?", String.class, other.run()))
			.isEqualTo("PROCESSING");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_review_snapshot WHERE opportunity_revision_id = ?",
			Integer.class, other.revision())).isZero();
	}

	@Test
	void 영역_상태별_건수는_채택_안_된_공고의_구조화_결과까지_센다() throws Exception {
		Map<String, Integer> before = areaCounts();
		Attempt adopted = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1), new Area("EVALUATION", "SUCCEEDED", 1),
			new Area("TASK", "SUCCEEDED", 1)), "TASK");
		step.finish(adopted.revision(), adopted.run(), adopted.lease(), adopted.s1(), adopted.set(), finalResponse());
		// 평가 항목이 없는 공고: 채택되지 않지만 건수에는 나와야 한다
		Attempt noEvaluation = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1),
			new Area("EVALUATION", "NOT_FOUND_IN_PROCESSED_INPUT", 0), new Area("TASK", "PARTIAL", null)), "TASK");
		step.finish(noEvaluation.revision(), noEvaluation.run(), noEvaluation.lease(), noEvaluation.s1(), noEvaluation.set(),
			finalResponse());
		// 항목 수 미상(SUCCEEDED인데 item_count NULL)은 정상 0건과 따로 센다(AI 리뷰)
		Attempt unknownCount = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", null),
			new Area("EVALUATION", "SUCCEEDED", 0), new Area("TASK", "NOT_FOUND_IN_PROCESSED_INPUT", null)), "TASK");
		step.finish(unknownCount.revision(), unknownCount.run(), unknownCount.lease(), unknownCount.s1(), unknownCount.set(),
			finalResponse());

		Map<String, Integer> after = areaCounts();
		Map<String, Integer> diff = new java.util.TreeMap<>();
		after.forEach((k, v) -> {
			if (v - before.getOrDefault(k, 0) != 0) {
				diff.put(k, v - before.getOrDefault(k, 0));
			}
		});
		assertThat(diff).containsOnly(Map.entry("ELIGIBILITY/HAS_ITEMS/adopted", 1), Map.entry("EVALUATION/HAS_ITEMS/adopted", 1),
			Map.entry("TASK/HAS_ITEMS/adopted", 1), Map.entry("ELIGIBILITY/HAS_ITEMS/not-adopted", 1),
			Map.entry("EVALUATION/EMPTY/not-adopted", 2), Map.entry("TASK/PARTIAL/not-adopted", 1),
			Map.entry("ELIGIBILITY/COUNT_UNKNOWN/not-adopted", 1), Map.entry("TASK/COUNT_UNKNOWN/not-adopted", 1));
	}

	@Test
	void 채택_뒤_문서가_늘거나_보류되면_채택_뒤_문서_변경으로_보인다() throws Exception {
		Attempt grown = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1), new Area("EVALUATION", "SUCCEEDED", 1),
			new Area("TASK", "SUCCEEDED", 1)), "TASK");
		step.finish(grown.revision(), grown.run(), grown.lease(), grown.s1(), grown.set(), finalResponse());
		Attempt failed = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1), new Area("EVALUATION", "SUCCEEDED", 1),
			new Area("TASK", "SUCCEEDED", 1)), "TASK");
		step.finish(failed.revision(), failed.run(), failed.lease(), failed.s1(), failed.set(), finalResponse());
		assertThat(holds.adoptedInputStale(100_000)).doesNotContain(grown.revision(), failed.revision());

		// 채택 뒤 새 문서가 들어와 파싱까지 끝남 / 문서 파싱이 실패로 바뀜
		parse(grown.revision(), document(grown.revision()));
		jdbc.update("UPDATE document SET extraction_status = 'FAILED' WHERE opportunity_revision_id = ?", failed.revision());

		assertThat(holds.adoptedInputStale(100_000)).contains(grown.revision(), failed.revision());
		assertThat(holds.counts().get(NoticeStructuringHoldQuery.ADOPTED_INPUT_STALE)).isGreaterThanOrEqualTo(2);
	}

	private Map<String, Integer> areaCounts() {
		Map<String, Integer> result = new java.util.TreeMap<>();
		areaStatus.counts().forEach(r -> result.put(r.area() + "/" + r.status() + "/" + (r.adopted() ? "adopted" : "not-adopted"),
			r.count()));
		return result;
	}

	@Test
	void 이전_시도의_R을_새_시도_임대로_넘기면_채택하지_않고_아무것도_남기지_않는다() throws Exception {
		// AI 재현: 이전 시도의 R + 새 시도의 정상 임대 → 채택되고 새 시도가 SUCCEEDED로 끝났다
		Attempt first = attempt(List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1), new Area("EVALUATION", "SUCCEEDED", 1),
			new Area("TASK", "SUCCEEDED", 1)), "TASK");
		store.finishAttempt(first.run(), "FAILED", Instant.now(), "TEST", null);
		String key = jdbc.queryForObject("SELECT input_key FROM notice_input_selection_item WHERE input_selection_id = ?",
			String.class, first.s1());
		var second = store.startAttempt(first.revision(), "structuring/v2", List.of(new InputRef(key, FILE)), T);
		assertThat(store.markProcessing(second.runId(), "job-" + second.runId(), T)).isTrue();
		UUID lease = calls.lease(second.runId(), Duration.ofMinutes(10), Instant.now());

		assertThatThrownBy(() -> step.finish(first.revision(), second.runId(), lease, first.s1(), first.set(), finalResponse()))
			.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("이 시도의 구조화 결과가 아닙니다");
		assertThat(jdbc.queryForObject("SELECT run_status FROM processing_run WHERE id = ?", String.class, second.runId()))
			.isEqualTo("PROCESSING");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_adoption_pointer WHERE opportunity_revision_id = ?",
			Integer.class, first.revision())).isZero();
	}

	@Test
	void 임대_확인은_함수_실행_권한_없이_processing_run_권한만으로_된다() {
		// BE3 리뷰 P1: fn_be2_lock_structuring_run은 PUBLIC 회수·앱 역할 미부여라 운영 앱 역할에서 42501이었다.
		// processing_run SELECT·UPDATE만 가진 역할(운영 앱 역할의 이 표 권한과 같음)로 바꿔 임대 확인을 부른다
		Attempt a = attempt(List.of(new Area("TASK", "SUCCEEDED", 1)), "TASK");
		String role = "be2_lease_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		UUID locked = tx.execute(s -> {
			jdbc.execute("CREATE ROLE " + role + " NOLOGIN");
			jdbc.execute("GRANT USAGE ON SCHEMA " + jdbc.queryForObject("SELECT current_schema()", String.class) + " TO " + role);
			jdbc.execute("GRANT SELECT, UPDATE ON processing_run TO " + role);
			assertThat(jdbc.queryForObject("SELECT has_function_privilege(?, 'fn_be2_lock_structuring_run(uuid, uuid)', 'EXECUTE')",
				Boolean.class, role)).as("함수 실행 권한은 없다").isFalse();
			jdbc.execute("SET LOCAL ROLE " + role);
			UUID revision = step.lockLease(a.run(), a.lease());
			assertThatThrownBy(() -> step.lockLease(a.run(), UUID.randomUUID()))
				.isInstanceOf(NoticeStructuringAdoptionStep.LeaseLost.class);
			s.setRollbackOnly();
			return revision;
		});
		assertThat(locked).isEqualTo(a.revision());
	}

	/** 이 시도에서 stage1 모델 호출이 응답까지 받았다(유료 호출 기록). */
	private void paidModelCall(Attempt a) throws Exception {
		JsonNode next;
		try (InputStream in = Objects.requireNonNull(getClass()
			.getResourceAsStream("/contracts/ai-structuring-v2/normal/01.response.json"))) {
			next = jsonMapper.readTree(in).get("nextModelRequest");
		}
		UUID call = calls.prepareModel(a.run(), a.lease(), StructuringModelRequest.prepare(next));
		calls.markSending(call, a.lease());
		calls.recordResult(call, a.lease(), new NoticeStructuringCallStore.Result("RESPONDED", 200,
			"{}".getBytes(StandardCharsets.UTF_8), 2L, true, null, null, null, "req-1", "gpt", 1, 1));
	}

	// ---- 구조화 실행기 한 바퀴 ----

	@Autowired
	NoticeStructuringTargetQuery targets;

	@Autowired
	NoticeStructuringAdoptionStep adoptionStep;

	@Autowired
	org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate namedJdbc;

	private NoticeStructuringExecutor executor(NoticeStructuringModelStage model) {
		return new NoticeStructuringExecutor(targets, s1Rule, store, calls, adoptionStep, model, namedJdbc,
			java.time.Clock.systemUTC());
	}

	/** 처리할 공고 확정 버전(파싱 끝남). 대상 고르기에서 맨 앞에 오도록 확정 시각을 가장 이르게 둔다. */
	private UUID readyRevision() {
		UUID revision = revision();
		parse(revision, document(revision));
		place(Instant.parse("2000-01-01T00:00:00Z"), revision);
		return revision;
	}

	/**
	 * 대상 순서 맞추기: 확정 시각(지정 목록 경로 순서)과 대표 마감(전체 모드 순서, 11-14)을 같은 순서로 옮긴다. 확정 시각이 이를수록
	 * 마감도 이르게(모두 마감 여유 12시간 이후), 2100년 이후는 아주 뒤(다른 시험 대상보다 뒤)로 둔다.
	 */
	private void place(Instant finalizedAt, UUID... revisions) {
		long minutes = finalizedAt.isBefore(Instant.parse("2100-01-01T00:00:00Z"))
			? Duration.ofHours(NoticeStructuringTargetQuery.DEADLINE_MARGIN_HOURS + 1).toMinutes()
				+ java.time.temporal.ChronoUnit.DAYS.between(Instant.parse("1980-01-01T00:00:00Z"), finalizedAt) / 365
			: Duration.ofDays(3650).toMinutes();
		for (UUID revision : revisions) {
			jdbc.update("UPDATE opportunity_revision SET finalized_at = ? WHERE id = ?", Timestamp.from(finalizedAt), revision);
			jdbc.update("UPDATE opportunity_deadlines SET ends_at = ? WHERE opportunity_revision_id = ?",
				Timestamp.from(Instant.now().plus(Duration.ofMinutes(minutes))), revision);
		}
	}

	@Test
	void 실행기는_임대를_얻기_전에_끊긴_시도를_닫아_그_공고가_다시_대상이_되게_한다() {
		// BE3 리뷰 P1: 시도 시작 → PROCESSING → 임대 사이에 프로세스가 끝나면 QUEUED·임대 없는 PROCESSING이 남는다
		UUID queuedRevision = readyRevision();
		UUID processingRevision = readyRevision();
		UUID freshRevision = readyRevision();
		var queued = store.startAttempt(queuedRevision, "structuring/v2", List.of(), T);
		var processing = store.startAttempt(processingRevision, "structuring/v2", List.of(), T);
		assertThat(store.markProcessing(processing.runId(), null, T)).isTrue();
		var fresh = store.startAttempt(freshRevision, "structuring/v2", List.of(), T);
		// 앞의 둘은 한참 전에 만든 시도, 마지막은 방금 만든 시도(정상 진행 중일 수 있어 건드리지 않는다)
		jdbc.update("UPDATE processing_run SET created_at = clock_timestamp() - interval '10 minutes' WHERE id IN (?, ?)",
			queued.runId(), processing.runId());
		jdbc.update("UPDATE processing_run SET created_at = clock_timestamp() WHERE id = ?", fresh.runId());
		assertThat(targets.next(100_000).stream().map(NoticeStructuringTargetQuery.Target::revisionId))
			.doesNotContain(queuedRevision, processingRevision);

		NoticeStructuringExecutor.Summary orphanSummary = executor(new NoticeStructuringModelStage.Unavailable()).runOnce(100_000);

		// 임대 만료 회수와 따로 센다
		assertThat(orphanSummary.orphaned()).isGreaterThanOrEqualTo(2);
		assertThat(jdbc.queryForMap("SELECT run_status, error_code FROM processing_run WHERE id = ?", queued.runId()))
			.containsEntry("run_status", "FAILED").containsEntry("error_code", NoticeStructuringExecutor.ATTEMPT_ORPHANED);
		assertThat(jdbc.queryForMap("SELECT run_status, error_code FROM processing_run WHERE id = ?", processing.runId()))
			.containsEntry("run_status", "FAILED").containsEntry("error_code", NoticeStructuringExecutor.ATTEMPT_ORPHANED);
		assertThat(jdbc.queryForObject("SELECT run_status FROM processing_run WHERE id = ?", String.class, fresh.runId()))
			.isEqualTo("QUEUED");
		// 유료 호출이 나간 적이 없으므로 승인 없이 다시 대상이 된다
		assertThat(targets.next(100_000).stream().map(NoticeStructuringTargetQuery.Target::revisionId))
			.contains(queuedRevision, processingRevision).doesNotContain(freshRevision);
		// 뒷정리: 방금 만든 시도가 다른 시험의 대상 고르기에 남지 않게 닫는다
		store.finishAttempt(fresh.runId(), "CANCELLED", T.plusSeconds(1), null, null);
	}

	@Test
	void 실행기는_가운데_구간이_없으면_새_시도를_시작하지_않는다() {
		UUID revision = readyRevision();

		NoticeStructuringExecutor.Summary summary = executor(new NoticeStructuringModelStage.Unavailable()).runOnce(1);

		assertThat(summary.modelAvailable()).isFalse();
		assertThat(summary.started()).isZero();
		// 시도 3회 상한을 깎지 않는다
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM processing_run WHERE opportunity_revision_id = ? AND run_type = 'NOTICE_STRUCTURING'""",
			Integer.class, revision)).isZero();
	}

	@Test
	void 실행기는_대상을_골라_S1_시도_가운데_구간_뒤_구간까지_한_바퀴에_잇는다() throws Exception {
		UUID revision = readyRevision();
		JsonNode response = finalResponse();
		NoticeStructuringModelStage fake = new NoticeStructuringModelStage() {
			@Override
			public boolean available() {
				return true;
			}

			@Override
			public Outcome run(Attempt attempt) {
				String key = jdbc.queryForObject("SELECT input_key FROM notice_input_selection_item WHERE input_selection_id = ?",
					String.class, attempt.inputSelectionId());
				UUID set = sealResult(attempt.revisionId(), attempt.runId(), key, List.of(new Area("ELIGIBILITY", "SUCCEEDED", 1),
					new Area("EVALUATION", "SUCCEEDED", 1), new Area("TASK", "SUCCEEDED", 1)), "TASK");
				return Outcome.finished(set, response);
			}
		};

		NoticeStructuringExecutor.Summary summary = executor(fake).runOnce(1);

		assertThat(summary.modelAvailable()).isTrue();
		assertThat(summary.results()).containsEntry(revision, "ADOPTED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_adoption_pointer WHERE opportunity_revision_id = ?",
			Integer.class, revision)).isEqualTo(1);
		assertThat(jdbc.queryForObject("""
			SELECT run_status FROM processing_run WHERE opportunity_revision_id = ? AND run_type = 'NOTICE_STRUCTURING'""",
			String.class, revision)).isEqualTo("SUCCEEDED");
		// 채택된 버전은 다음 바퀴 대상이 아니다
		assertThat(targets.next(100_000).stream().map(NoticeStructuringTargetQuery.Target::revisionId)).doesNotContain(revision);
	}

	@Test
	void 복구_설정이_있으면_실행기는_그_공고_버전만_새_시도를_시작하고_다른_공고는_건드리지_않는다() {
		UUID other = readyRevision();
		UUID target = readyRevision();
		// 다른 공고가 대상 순서상 앞에 오도록(복구가 없으면 이 공고부터 시도한다)
		place(Instant.parse("1999-01-01T00:00:00Z"), other);
		java.util.List<UUID> started = new java.util.ArrayList<>();
		NoticeStructuringModelStage recordOnly = new NoticeStructuringModelStage() {
			@Override
			public boolean available() {
				return true;
			}

			@Override
			public Outcome run(Attempt attempt) {
				started.add(attempt.revisionId());
				return Outcome.failed("TEST_STOP");
			}
		};
		NoticeStructuringExecutor executor = executor(recordOnly);
		executor.recovery = new StructuringRecovery(target, "v4.3", "notice-structure-0.1", "seg-v2", "s1", "s2", 2);

		NoticeStructuringExecutor.Summary summary = executor.runOnce(5);

		assertThat(started).containsExactly(target);
		assertThat(summary.results()).containsOnlyKeys(target);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM processing_run WHERE opportunity_revision_id = ? AND run_type = 'NOTICE_STRUCTURING'""",
			Integer.class, other)).isZero();
		// 대상 조회도 그 버전만
		assertThat(targets.next(100_000, target)).extracting(NoticeStructuringTargetQuery.Target::revisionId)
			.containsExactly(target);
		assertThat(targets.next(100_000, other)).extracting(NoticeStructuringTargetQuery.Target::revisionId).containsExactly(other);
		// 공유 DB: 이 시험의 두 공고가 다른 시험의 대상 순서를 앞지르지 않게 대상에서 뺀다
		jdbc.update("UPDATE opportunity SET record_status = 'CANCELLED' WHERE id IN (SELECT opportunity_id FROM opportunity_revision WHERE id IN (?, ?))",
			other, target);
	}

	@Test
	void 일반_경로_지정_목록이_있으면_새_시도는_그_공고_버전들만이고_복구_설정이_있으면_복구가_우선한다() {
		UUID other = readyRevision();
		UUID first = readyRevision();
		UUID second = readyRevision();
		// 다른 공고가 대상 순서상 앞에 오도록(지정 목록이 없으면 이 공고부터 시도한다)
		place(Instant.parse("1999-01-01T00:00:00Z"), other);
		java.util.List<UUID> started = new java.util.ArrayList<>();
		NoticeStructuringModelStage recordOnly = new NoticeStructuringModelStage() {
			@Override
			public boolean available() {
				return true;
			}

			@Override
			public Outcome run(Attempt attempt) {
				started.add(attempt.revisionId());
				return Outcome.failed("TEST_STOP");
			}
		};
		NoticeStructuringExecutor executor = executor(recordOnly);
		// 설정값 그대로(쉼표 목록, 앞뒤 공백·중복·빈 칸 허용)
		executor.targetRevisionIds(java.util.List.of(" " + first, second.toString(), "", first.toString()));
		assertThat(executor.targetRevisionIds).containsExactly(first, second);

		NoticeStructuringExecutor.Summary summary = executor.runOnce(5);

		assertThat(started).containsExactlyInAnyOrder(first, second);
		assertThat(summary.results()).containsOnlyKeys(first, second);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM processing_run WHERE opportunity_revision_id = ? AND run_type = 'NOTICE_STRUCTURING'""",
			Integer.class, other)).isZero();

		// 복구 설정이 함께 있으면 복구 1건이 우선한다
		executor.recovery = new StructuringRecovery(other, "v4.3", "notice-structure-0.1", "seg-v2", "s1", "s2", 2);
		assertThat(executor.newAttemptScope()).containsExactly(other);
		// 둘 다 없으면 전체(null), 빈 목록 조회는 아무것도 고르지 않는다
		executor.recovery = StructuringRecovery.NONE;
		executor.targetRevisionIds(java.util.List.of());
		assertThat(executor.newAttemptScope()).isNull();
		assertThat(targets.next(100_000, java.util.List.<UUID>of())).isEmpty();
		assertThat(targets.next(100_000, java.util.List.of(first, other))).extracting(NoticeStructuringTargetQuery.Target::revisionId)
			.doesNotContain(second);
		// 공유 DB: 이 시험의 공고가 다른 시험의 대상 순서를 앞지르지 않게 대상에서 뺀다
		jdbc.update("UPDATE opportunity SET record_status = 'CANCELLED' WHERE id IN (SELECT opportunity_id FROM opportunity_revision WHERE id IN (?, ?, ?))",
			other, first, second);
	}

	@Test
	void 전체_모드는_하루_상한에_닿으면_새_시도를_멈추고_지정_목록에는_상한을_적용하지_않는다() {
		UUID first = readyRevision();
		UUID second = readyRevision();
		// 전체 모드는 마감 가까운 순: 이 시험의 두 공고가 맨 앞에 오도록 마감을 가장 이르게 둔다
		jdbc.update("UPDATE opportunity_deadlines SET ends_at = ? WHERE opportunity_revision_id = ?",
			Timestamp.from(Instant.now().plus(Duration.ofHours(NoticeStructuringTargetQuery.DEADLINE_MARGIN_HOURS).plusMinutes(5))), first);
		jdbc.update("UPDATE opportunity_deadlines SET ends_at = ? WHERE opportunity_revision_id = ?",
			Timestamp.from(Instant.now().plus(Duration.ofHours(NoticeStructuringTargetQuery.DEADLINE_MARGIN_HOURS).plusMinutes(6))), second);
		java.util.List<UUID> started = new java.util.ArrayList<>();
		NoticeStructuringModelStage recordOnly = new NoticeStructuringModelStage() {
			@Override
			public boolean available() {
				return true;
			}

			@Override
			public Outcome run(Attempt attempt) {
				started.add(attempt.revisionId());
				return Outcome.failed("TEST_STOP");
			}
		};
		// 오늘 시작 수가 다른 시험의 시도와 섞이지 않게 먼 날짜의 시계를 쓴다(시도 시작 시각 = 실행기 시계)
		NoticeStructuringExecutor executor = new NoticeStructuringExecutor(targets, s1Rule, store, calls, adoptionStep,
			recordOnly, namedJdbc, java.time.Clock.fixed(Instant.parse("2099-01-01T03:00:00Z"), java.time.ZoneOffset.UTC));
		executor.dailyLimit = 1;
		assertThat(executor.fullModeRemainingToday()).isEqualTo(1);

		assertThat(executor.runOnce(5).started()).isEqualTo(1);
		assertThat(started).containsExactly(first);
		assertThat(executor.fullModeRemainingToday()).isZero();
		// 상한에 닿은 뒤 전체 모드는 새 시도를 시작하지 않는다
		assertThat(executor.runOnce(5).started()).isZero();
		assertThat(started).containsExactly(first);

		// 지정 목록 경로에는 상한을 적용하지 않는다
		executor.targetRevisionIds(java.util.List.of(second.toString()));
		assertThat(executor.runOnce(5).results()).containsOnlyKeys(second);
		assertThat(started).containsExactly(first, second);
		// 상한 0 이하는 상한 없음
		executor.dailyLimit = 0;
		assertThat(executor.fullModeRemainingToday()).isEqualTo(Integer.MAX_VALUE);
		// 공유 DB: 이 시험의 공고가 다른 시험의 대상 순서를 앞지르지 않게 대상에서 뺀다
		jdbc.update("UPDATE opportunity SET record_status = 'CANCELLED' WHERE id IN (SELECT opportunity_id FROM opportunity_revision WHERE id IN (?, ?))",
			first, second);
	}

	@Test
	void 실행기는_가운데_구간이_실패하면_그_사유로_시도를_끝낸다() {
		UUID revision = readyRevision();
		NoticeStructuringModelStage failing = new NoticeStructuringModelStage() {
			@Override
			public boolean available() {
				return true;
			}

			@Override
			public Outcome run(Attempt attempt) {
				return Outcome.failed("AI_POSTPROCESS_REJECTED");
			}
		};

		NoticeStructuringExecutor.Summary summary = executor(failing).runOnce(1);

		assertThat(summary.results()).containsEntry(revision, "FAILED:AI_POSTPROCESS_REJECTED");
		assertThat(jdbc.queryForMap("""
			SELECT run_status, error_code FROM processing_run WHERE opportunity_revision_id = ? AND run_type = 'NOTICE_STRUCTURING'""",
			revision)).containsEntry("run_status", "FAILED").containsEntry("error_code", "AI_POSTPROCESS_REJECTED");
	}

	@Test
	void 실행기는_AI_후처리가_답하지_않으면_그_바퀴를_멈추고_잠시_새_시도를_시작하지_않는다() {
		// 같은 장애로 여러 버전의 시도 횟수(버전당 3회)를 한꺼번에 소진하지 않는다
		UUID first = readyRevision();
		UUID second = readyRevision();
		java.util.concurrent.atomic.AtomicInteger ran = new java.util.concurrent.atomic.AtomicInteger();
		NoticeStructuringModelStage down = new NoticeStructuringModelStage() {
			@Override
			public boolean available() {
				return true;
			}

			@Override
			public Outcome run(Attempt attempt) {
				ran.incrementAndGet();
				return Outcome.failed(PostprocessModelStage.AI_UNAVAILABLE + ":TRANSPORT_ERROR");
			}
		};
		NoticeStructuringExecutor executor = executor(down);

		NoticeStructuringExecutor.Summary summary = executor.runOnce(2);

		// 첫 실패에서 멈춘다: 두 번째 대상은 시도를 만들지 않는다
		assertThat(ran.get()).isEqualTo(1);
		assertThat(summary.results()).hasSize(1);
		assertThat(summary.results().values()).containsExactly("FAILED:" + PostprocessModelStage.AI_UNAVAILABLE + ":TRANSPORT_ERROR");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM processing_run WHERE opportunity_revision_id IN (?, ?) AND run_type = 'NOTICE_STRUCTURING'""",
			Long.class, first, second)).isEqualTo(1L);

		// 쉬는 동안에는 다음 바퀴도 새 시도를 시작하지 않는다
		NoticeStructuringExecutor.Summary next = executor.runOnce(2);
		assertThat(ran.get()).isEqualTo(1);
		assertThat(next.started()).isZero();
		assertThat(next.modelAvailable()).isFalse();
		// 다른 시험의 대상 고르기에 끼어들지 않게 맨 뒤로 보낸다
		place(Instant.parse("2999-01-01T00:00:00Z"), first, second);
	}

	@Test
	void 실행기는_시도_중_예상_못한_예외가_나면_진행_중인_호출이_없을_때_바로_닫고_원인을_남긴다() {
		// 다른 시험이 남긴 대상보다 앞에 오도록 확정 시각을 더 이르게 둔다
		UUID quiet = readyRevision();
		place(Instant.parse("1990-01-01T00:00:00Z"), quiet);
		NoticeStructuringModelStage boom = new NoticeStructuringModelStage() {
			@Override
			public boolean available() {
				return true;
			}

			@Override
			public Outcome run(Attempt attempt) {
				throw new IllegalStateException("깨진 상태");
			}
		};

		NoticeStructuringExecutor.Summary summary = executor(boom).runOnce(1);
		place(Instant.parse("2999-01-01T00:00:00Z"), quiet);

		assertThat(summary.results()).containsEntry(quiet, "ERROR:IllegalStateException");
		assertThat(jdbc.queryForMap("""
			SELECT run_status, error_code, error_message FROM processing_run
			WHERE opportunity_revision_id = ? AND run_type = 'NOTICE_STRUCTURING'""", quiet))
			.containsEntry("run_status", "FAILED").containsEntry("error_code", NoticeStructuringExecutor.UNEXPECTED_ERROR)
			.containsEntry("error_message", "IllegalStateException: 깨진 상태");

		// 보내는 중인 호출이 있으면 그 호출 상태를 함께 정리하는 임대 만료 회수에 맡긴다(시도는 PROCESSING으로 남는다)
		UUID sending = readyRevision();
		place(Instant.parse("1990-01-01T00:00:00Z"), sending);
		NoticeStructuringModelStage boomWhileSending = new NoticeStructuringModelStage() {
			@Override
			public boolean available() {
				return true;
			}

			@Override
			public Outcome run(Attempt attempt) {
				UUID call = calls.prepareAiPostprocess(attempt.runId(), attempt.lease(), "{}".getBytes(StandardCharsets.UTF_8));
				calls.markSending(call, attempt.lease());
				throw new IllegalStateException("보내는 중");
			}
		};

		executor(boomWhileSending).runOnce(1);
		place(Instant.parse("2999-01-01T00:00:00Z"), sending);

		assertThat(jdbc.queryForObject("""
			SELECT run_status FROM processing_run WHERE opportunity_revision_id = ? AND run_type = 'NOTICE_STRUCTURING'""",
			String.class, sending)).isEqualTo("PROCESSING");
	}

	/** 시도에 묶인 R(세 영역, 011 하나 + 근거)을 만들어 봉인한다. */
	private UUID sealResult(UUID revision, UUID run, String key, List<Area> areas, String requirementType) {
		String prs = key.substring(6);
		Map<String, Object> parse = jdbc.queryForMap(
			"SELECT id, document_id FROM notice_document_parse_result WHERE parse_result_id = ?", prs);
		UUID set = store.open(revision, run, new SetSpec("AI_STRUCTURING", "ai-1", "postprocess/v2",
				Map.of("pipeline", "p1"), "res-" + run, "a".repeat(64)),
			List.of(new Input(key, "DOCUMENT", (UUID) parse.get("document_id"), (UUID) parse.get("id"), null, FILE, Map.of())));
		Map<String, Object> scope = new LinkedHashMap<>();
		scope.put("parseResultId", prs);
		scope.put("contentFingerprint", FILE);
		scope.put("requiredAreas", PostprocessRequest.AREAS);
		UUID task = IdGenerator.newId();
		store.storeItems(set, List.of(new Outcome(key, "PROCESSED", true, scope)), areas,
			List.of(new Requirement(task, null, "t-1", 0, requirementType, "데이터 플랫폼 구축", "통합 데이터 플랫폼을 구축한다", true,
				"/tasks/0")));
		UUID span = jdbc.queryForObject("SELECT id FROM evidence_span WHERE span_key = ?", UUID.class, prs + ":b-0001");
		store.storeEvidence(set, List.of(new PostprocessEvidenceLinker.Link(IdGenerator.newId(), "REQUIREMENT", task, "t-1",
			null, "DIRECT", span, null)));
		store.seal(set, "c-" + set, ResultSetSealHash.SCHEMA);
		return set;
	}

	// ---- 도우미: 문서 파싱 → S1 → 시도(PROCESSING) → R(011 하나 + 근거, 봉인 v2) ----

	private Attempt attempt(List<Area> areas, String requirementType) {
		UUID revision = revision();
		UUID doc = document(revision);
		parse(revision, doc);
		var s1 = s1Rule.select(revision);
		assertThat(s1.selected()).isTrue();
		String key = jdbc.queryForObject("SELECT input_key FROM notice_input_selection_item WHERE input_selection_id = ?",
			String.class, s1.inputSelectionId());
		String prs = key.substring(6);
		var run = store.startAttempt(revision, "structuring/v2", List.of(new InputRef(key, FILE)), T);
		assertThat(store.markProcessing(run.runId(), "job-" + run.runId(), T)).isTrue();
		UUID lease = calls.lease(run.runId(), Duration.ofMinutes(10), Instant.now());
		assertThat(lease).isNotNull();
		Map<String, Object> parse = jdbc.queryForMap(
			"SELECT id, document_id FROM notice_document_parse_result WHERE parse_result_id = ?", prs);
		UUID set = store.open(revision, run.runId(), new SetSpec("AI_STRUCTURING", "ai-1", "postprocess/v2",
				Map.of("pipeline", "p1"), "res-" + run.runId(), "a".repeat(64)),
			List.of(new Input(key, "DOCUMENT", (UUID) parse.get("document_id"), (UUID) parse.get("id"), null, FILE, Map.of())));
		Map<String, Object> scope = new LinkedHashMap<>();
		scope.put("parseResultId", prs);
		scope.put("contentFingerprint", FILE);
		scope.put("requiredAreas", PostprocessRequest.AREAS);
		UUID task = IdGenerator.newId();
		store.storeItems(set, List.of(new Outcome(key, "PROCESSED", true, scope)), areas,
			List.of(new Requirement(task, null, "t-1", 0, requirementType, "데이터 플랫폼 구축", "통합 데이터 플랫폼을 구축한다", true,
				"/tasks/0")));
		UUID span = jdbc.queryForObject("SELECT id FROM evidence_span WHERE span_key = ?", UUID.class, prs + ":b-0001");
		store.storeEvidence(set, List.of(new PostprocessEvidenceLinker.Link(IdGenerator.newId(), "REQUIREMENT", task, "t-1",
			null, "DIRECT", span, null)));
		store.seal(set, "c-" + set, ResultSetSealHash.SCHEMA);
		return new Attempt(revision, s1.inputSelectionId(), run.runId(), lease, set);
	}

	private JsonNode finalResponse() throws Exception {
		try (InputStream in = Objects.requireNonNull(getClass()
			.getResourceAsStream("/contracts/ai-structuring-v2/normal/03.response.json"))) {
			return jsonMapper.readTree(in);
		}
	}

	private void parse(UUID revision, UUID document) {
		UUID run = recorder.start(revision, document, 1, FILE, "test-policy", T).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, T, T.plus(Duration.ofMinutes(5)))).isTrue();
		String prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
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
		parseStore.accept(run, new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARSED, "COMPLETE", "a".repeat(64),
			"pipe-1", "b".repeat(64)), null);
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

	/** 공고 확정 버전 + seq=1 초기 015(수집 SUCCEEDED, 추출·정규화 NOT_STARTED, 검수 UNREVIEWED). */
	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26AA" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		QualityState quality = NoticeQualityPolicy.withStages("SUCCEEDED", "NOT_STARTED", "NOT_STARTED", "UNREVIEWED");
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '자동 승인 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        CAST(? AS jsonb), ?, 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, jsonMapper.writeValueAsString(quality.stateJson()),
			quality.overallStatus(), Timestamp.from(T));
		tx.executeWithoutResult(status -> transitions.recordInitial(id, quality, new Actor(Actor.Type.SYSTEM, "test"),
			new Reason("TEST", "초기"), NoticeQualityPolicy.VERSION, T));
		// 실행기 전체 모드 대상 조건(서비스 범위 안 + 마감 전)
		StructuringTargetFixture.eligible(jdbc, id, Instant.now().plus(java.time.Duration.ofDays(30)));
		return id;
	}
}
