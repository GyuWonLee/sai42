package a509.sai42.analysis.worker;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline.Stage;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

/**
 * 체크리스트 §2 실패·보류 종료와 점유 해제를 실제 마이그레이션(111 항목 전이 가드·작업 집계 트리거 포함)에서 검증한다.
 * 정상 점유 → 보류/실패 종료 → 작업 집계, 다른 점유 세대·이미 끝난 항목·최종화 단계는 바꾸지 않는 것을 본다.
 */
@Testcontainers
class AnalysisItemOutcomeDatabaseTest {
	@Container static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");
	static JdbcTemplate jdbc;
	static TransactionTemplate tx;
	static AnalysisItemClaimRepository claims;
	static AnalysisItemFailureRecorder recorder;

	@BeforeAll static void migrate() throws Exception {
		try (var c = DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
		}
		Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
			.locations("classpath:db/migration").load().migrate();
		var ds = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
		jdbc = new JdbcTemplate(ds);
		var manager = new JdbcTransactionManager(ds);
		tx = new TransactionTemplate(manager);
		var named = new NamedParameterJdbcTemplate(ds);
		claims = new AnalysisItemClaimRepository(named);
		recorder = new AnalysisItemFailureRecorder(new AnalysisItemOutcomeRepository(named), manager);
	}

	/** 한 작업에 항목 n개(공개 범위, 신청 단위)를 QUEUED로 만든다. */
	static UUID job(int items) {
		UUID company = UUID.randomUUID(), job = UUID.randomUUID();
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')",
			company, String.format("%010d", Math.abs(company.getLeastSignificantBits() % 10_000_000_000L)));
		jdbc.update("""
			INSERT INTO analysis_jobs (id, data_basis, trigger_type, application_context_json, application_context_hash,
			    rules_version, requested_at)
			VALUES (?, 'PUBLIC_ONLY', 'SCHEDULED_DAILY_REFRESH', fn_be3_normalize_application_context('{}'::jsonb),
			    fn_be3_application_context_hash('{}'::jsonb), 'task-fit-v1', now())
			""", job);
		for (int i = 0; i < items; i++) {
			UUID unit = UUID.randomUUID();
			String key = "OUT" + unit.toString().substring(0, 8);
			jdbc.update("""
				INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
				    opportunity_kind, unit_type, source_record_key, source_unit_key)
				VALUES (?, 'G2B', ?, now(), now(), 'ACTIVE', 'PROCUREMENT', 'APPLICATION_UNIT', ?, ?)
				""", unit, key, key, "unit-" + i);
			jdbc.update("""
				INSERT INTO analysis_job_items (id, analysis_job_id, company_id, opportunity_id, data_basis, request_sequence)
				VALUES (?, ?, ?, ?, 'PUBLIC_ONLY', 1)
				""", UUID.randomUUID(), job, company, unit);
		}
		return job;
	}

	static List<Claim> claimJob(UUID job) {
		// 다른 테스트 작업이 끼지 않게 이 작업 항목만 남을 때까지 점유한다
		return tx.execute(status -> claims.claim(100)).stream().filter(c -> c.jobId().equals(job)).toList();
	}

	static Map<String, Object> item(UUID id) {
		return jdbc.queryForMap("SELECT item_status, error_code, error_message, completed_at FROM analysis_job_items WHERE id = ?", id);
	}

	static Map<String, Object> jobRow(UUID id) {
		return jdbc.queryForMap("SELECT job_status, error_code, affected_notice_count, completed_notice_count FROM analysis_jobs WHERE id = ?", id);
	}

	@Test void holdClosesTheClaimedItemWithItsReasonAndTheJobCountsFollow() {
		UUID job = job(2);
		var claimed = claimJob(job);
		assertEquals(2, claimed.size());
		var hold = new AssessmentFailure(AssessmentFailure.Stage.PLAN, AssessmentFailure.Kind.PLAN_NOT_READY,
			"WEIGHTS_NOT_READY: fixed task weights are missing for the selected tasks");

		assertTrue(recorder.record(claimed.get(0), Stage.INFER, hold));
		var closed = item(claimed.get(0).itemId());
		assertEquals("FAILED", closed.get("item_status"));
		assertEquals("PLAN_NOT_READY", closed.get("error_code"));
		assertEquals("WEIGHTS_NOT_READY", closed.get("error_message"));
		assertNotNull(closed.get("completed_at"));
		// 나머지 항목이 남아 있으면 작업은 진행 중이고 집계만 따라간다
		assertEquals(Map.of("job_status", "PROCESSING", "affected_notice_count", 2, "completed_notice_count", 1),
			Map.of("job_status", jobRow(job).get("job_status"), "affected_notice_count", jobRow(job).get("affected_notice_count"),
				"completed_notice_count", jobRow(job).get("completed_notice_count")));

		assertTrue(recorder.record(claimed.get(1), Stage.SAVE_RESULTS,
			new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED)));
		assertEquals("COMPANY_ACCESS_REVOKED", item(claimed.get(1).itemId()).get("error_code"));
		assertEquals("FAILED", jobRow(job).get("job_status"));
		assertEquals("ANALYSIS_ITEM_FAILED", jobRow(job).get("error_code"));
	}

	@Test void anotherClaimGenerationOrAnAlreadyClosedItemIsNotChanged() {
		UUID job = job(1);
		var claim = claimJob(job).getFirst();
		var stale = new Claim(claim.itemId(), claim.jobId(), claim.companyId(), claim.noticeId(), claim.basis(),
			claim.profileVersion(), claim.noticeVersionNo(), claim.requestSequence(), claim.attempt() + 1,
			claim.contextJson(), claim.rulesVersion());
		var failure = new IllegalStateException("boom");

		assertFalse(recorder.record(stale, Stage.INFER, failure));
		assertEquals("PROCESSING", item(claim.itemId()).get("item_status"));

		assertTrue(recorder.record(claim, Stage.INFER, failure));
		assertEquals("INTERNAL_ERROR", item(claim.itemId()).get("error_code"));
		assertEquals("IllegalStateException", item(claim.itemId()).get("error_message"));
		// 다시 기록해도 이미 끝난 항목은 바꾸지 않는다
		assertFalse(recorder.record(claim, Stage.INFER, new IllegalArgumentException("again")));
		assertEquals("INTERNAL_ERROR", item(claim.itemId()).get("error_code"));
	}

	@Test void finalizationFailureKeepsTheItemForRecovery() {
		UUID job = job(1);
		var claim = claimJob(job).getFirst();
		assertFalse(recorder.record(claim, Stage.FINALIZE, new IllegalStateException("publication lock timeout")));
		assertEquals("PROCESSING", item(claim.itemId()).get("item_status"));
		assertEquals("PROCESSING", jobRow(job).get("job_status"));
	}

	@Test void recordingRefusesToJoinTheFailedWorkTransaction() {
		UUID job = job(1);
		var claim = claimJob(job).getFirst();
		assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status ->
			recorder.record(claim, Stage.INFER, new IllegalStateException("x"))));
		assertEquals("PROCESSING", item(claim.itemId()).get("item_status"));
	}

	/** 11-11 §3: 평가 항목 없는 공고의 보류는 사유 코드로 남고, 사유별 건수로 셀 수 있다. */
	@Test void holdReasonsAreCountedByCodeAndReason() {
		var since = java.time.Instant.now().minusSeconds(60);
		UUID job = job(3);
		var held = claimJob(job);
		var policy = new a509.sai42.analysis.llm.api.OfficialScoringPolicy(Map.of());
		var empty = assertThrows(AssessmentFailure.class, () -> policy.validate(List.of()));
		assertTrue(recorder.record(held.get(0), Stage.INFER, empty));
		assertTrue(recorder.record(held.get(1), Stage.INFER, empty));
		assertTrue(recorder.record(held.get(2), Stage.INFER, new AssessmentFailure(AssessmentFailure.Stage.PLAN,
			AssessmentFailure.Kind.PLAN_NOT_READY, "NO_SCORABLE_ITEM: Plan has no scorable item")));
		var counts = new AnalysisHoldReasonRepository(new NamedParameterJdbcTemplate(jdbc.getDataSource())).since(since);
		var first = counts.stream().filter(c -> "NO_OFFICIAL_CRITERIA".equals(c.reason())).findFirst().orElseThrow();
		assertEquals("PLAN_NOT_READY", first.code());
		assertEquals(2, first.items());
		assertTrue(counts.stream().anyMatch(c -> "NO_SCORABLE_ITEM".equals(c.reason()) && c.items() == 1));
		assertTrue(new AnalysisHoldReasonRepository(new NamedParameterJdbcTemplate(jdbc.getDataSource()))
			.since(java.time.Instant.now().plusSeconds(60)).isEmpty());
	}

	@Test void onlyCodeLikeReasonPrefixesAreKept() {
		assertEquals("TASKS_EMPTY_POLICY_PENDING",
			AnalysisItemFailureRecorder.reasonPrefix("TASKS_EMPTY_POLICY_PENDING: proven empty task area"));
		assertNull(AnalysisItemFailureRecorder.reasonPrefix("Required input is unprocessed; paid calls are not opened"));
		assertNull(AnalysisItemFailureRecorder.reasonPrefix(null));
	}

	// ---- 9.6 후처리 복구(11-11 설계 v2 §2-2) ----

	static a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted pending(int status) {
		return new a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted(
			a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted.Reason.PENDING, status, "fixture", null);
	}

	/**
	 * 검증 전에 멈춘 9.6 보관 응답이 없으면 이어 갈 것이 없다: 다시 올리지 않고 닫는다(임의 항목 재큐잉 방지).
	 * 보관 응답이 있는 재시도 일정·횟수·앱 역할 실행은 원장이 필요해 {@code Be3FinalizeAnalysisMigrationTest}가 확인한다.
	 */
	@Test void postprocessPendingWithoutAStoredResponseClosesTheItemInsteadOfRequeueing() {
		var retrying = new AnalysisItemFailureRecorder(new AnalysisItemOutcomeRepository(new NamedParameterJdbcTemplate(jdbc.getDataSource())),
			new JdbcTransactionManager(jdbc.getDataSource()), AnalysisItemFailureRecorder.PostprocessRetry.defaults(300));
		UUID job = job(1);
		var claim = claimJob(job).getFirst();
		// 다른 원인으로 감싸여 올라와도 원인 사슬에서 찾는다
		assertTrue(retrying.record(claim, Stage.INFER, new IllegalStateException("wrapped", pending(0))));
		var closed = item(claim.itemId());
		assertEquals("FAILED", closed.get("item_status"));
		assertEquals("TASK_MATCH_POSTPROCESS_PENDING", closed.get("error_code"));
		assertEquals("NO_STORED_RESPONSE", closed.get("error_message"));
		assertEquals(0, jdbc.queryForObject("SELECT postprocess_retry_count FROM analysis_job_items WHERE id = ?", Integer.class, claim.itemId()));
	}

	@Test void postprocessAuthFailureOrDisabledResumeClosesTheItem() {
		var retrying = new AnalysisItemFailureRecorder(new AnalysisItemOutcomeRepository(new NamedParameterJdbcTemplate(jdbc.getDataSource())),
			new JdbcTransactionManager(jdbc.getDataSource()), AnalysisItemFailureRecorder.PostprocessRetry.defaults(300));
		UUID job = job(2);
		var claimed = claimJob(job);
		// 보관 응답이 없으면 운영자 재개 대기로 둘 것이 없어 닫는다(보관 응답이 있으면 대기 — Be3FinalizeAnalysisMigrationTest)
		assertTrue(retrying.record(claimed.get(0), Stage.INFER, new a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted(
			a509.sai42.analysis.taskfit.integration.TaskMatchPostprocessInterrupted.Reason.AUTH, 401, "fixture", null)));
		assertEquals("TASK_MATCH_AI_AUTH", item(claimed.get(0).itemId()).get("error_code"));
		assertEquals("HTTP_401", item(claimed.get(0).itemId()).get("error_message"));
		// 스위치가 꺼져 있으면(재시도 없음) 지금처럼 닫되 사유 코드를 남긴다
		assertTrue(recorder.record(claimed.get(1), Stage.INFER, pending(0)));
		assertEquals("TASK_MATCH_POSTPROCESS_PENDING", item(claimed.get(1).itemId()).get("error_code"));
		assertEquals("RESUME_DISABLED", item(claimed.get(1).itemId()).get("error_message"));
	}

	@Test void defaultScheduleIsOneTwoFourEightSixteenThirtyMinutesAfterTheLedgerLease() {
		var retry = AnalysisItemFailureRecorder.PostprocessRetry.defaults(300);
		assertEquals(List.of(300L, 120L, 240L, 480L, 960L, 1800L), java.util.stream.IntStream.range(0, 6).mapToObj(retry::delaySeconds).toList());
		assertEquals(-1L, retry.delaySeconds(6));
		assertEquals(60L, AnalysisItemFailureRecorder.PostprocessRetry.defaults(30).delaySeconds(0), "lease가 짧으면 1분");
	}
}
