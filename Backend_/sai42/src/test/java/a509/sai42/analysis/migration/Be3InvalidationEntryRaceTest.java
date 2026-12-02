package a509.sai42.analysis.migration;

import static a509.sai42.analysis.migration.Be3FinalizeAnalysisMigrationTest.call;
import static a509.sai42.analysis.migration.Be3FinalizeAnalysisMigrationTest.jdbc;
import static a509.sai42.analysis.migration.Be3FinalizeAnalysisMigrationTest.scenario;
import static a509.sai42.analysis.migration.Be3FinalizeAnalysisMigrationTest.tx;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.fasterxml.jackson.databind.ObjectMapper;

import a509.sai42.analysis.invalidation.api.AnalysisInvalidationService;
import a509.sai42.analysis.invalidation.repository.AnalysisInvalidationRepository;
import a509.sai42.analysis.invalidation.service.AnalysisInvalidationServiceImpl;
import a509.sai42.analysis.invalidation.service.CompanyAnalysisInvalidationGateway;
import a509.sai42.analysis.migration.Be3FinalizeAnalysisMigrationTest.Scenario;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository;
import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidationGateway;
import a509.sai42.common.analysis.AnalysisInvalidator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.notice.version.JdbcNoticeInvalidationGateway;
import a509.sai42.notice.version.NoticeCancellationJudge;
import a509.sai42.notice.version.NoticeCancellationService;
import a509.sai42.notice.version.NoticeInvalidationGateway;
import a509.sai42.notice.version.ObservedServiceNotice;

/**
 * 무효화 진입 경로 경합·전체 롤백(체크리스트 §12 "두 진입 경로(탈퇴, 기업 정리)와 NOTICE 무효화를 실제 DB에서 경합·전체 롤백 시험").
 * 모든 마이그레이션을 올린 PG16에서 실제 함수·트리거·제약을 그대로 쓰고, 호출부도 운영 코드 그대로 쓴다.
 * <ul>
 *   <li>BE1 경로: {@link AnalysisInvalidator} → BE3 {@link CompanyAnalysisInvalidationGateway}(MANDATORY 프록시) →
 *       {@link AnalysisInvalidationServiceImpl} → {@link AnalysisInvalidationRepository} → {@code sp_invalidate_analyses}</li>
 *   <li>탈퇴 경로: 회원 탈퇴는 그 TX에서 무효화하지 않고 정리 대기(156)만 남긴다(UserWithdrawalService). 그 정리 대기는
 *       첫 관리자 연결({@code beforeFirstAdmin}: 기업 행을 먼저 잠근 뒤 무효화) 또는 정리 작업({@code CompanyAbandonmentCleanupJob}:
 *       무효화 뒤 기업 잠금)이 끝낸다. 둘 다 무효화 ID를 정리 대기 ID로, 발생 시각을 정리 기한으로 고정한다(같은 요청).</li>
 *   <li>BE2 경로: 실제 {@link NoticeCancellationService}(켜짐) + {@link JdbcNoticeInvalidationGateway}. 공고·신청 단위 FOR UPDATE 뒤 NOTICE 무효화</li>
 * </ul>
 * 픽스처는 {@link Be3FinalizeAnalysisMigrationTest}의 시나리오(게시 가능한 RUNNING 분석)를 이 클래스의 컨테이너로 돌려 쓴다.
 */
@Testcontainers
class Be3InvalidationEntryRaceTest {
	@Container static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");
	static final ObjectMapper MAPPER = new ObjectMapper();
	static final Instant OBSERVED = Instant.parse("2026-11-12T01:00:00Z");

	static DataSource data;
	static AnalysisInvalidator invalidator;
	ExecutorService pool;

	@BeforeAll static void migrate() throws Exception {
		try (var c = connect(); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
			s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO sai42_app");
			s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT EXECUTE ON FUNCTIONS TO sai42_app");
		}
		Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
			.locations("classpath:db/migration").load().migrate();
		data = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
		var manager = new JdbcTransactionManager(data);
		// 최종화 시험의 시나리오 도우미가 쓰는 정적 연결을 이 컨테이너로 돌린다(시험 클래스는 차례로 실행된다)
		Be3FinalizeAnalysisMigrationTest.jdbc = new JdbcTemplate(data);
		Be3FinalizeAnalysisMigrationTest.tx = new TransactionTemplate(manager);
		Be3FinalizeAnalysisMigrationTest.claims = new AnalysisItemClaimRepository(new NamedParameterJdbcTemplate(data));
		// 운영 빈과 같은 프록시 경계(MANDATORY)로 BE3 진입점을 조립한다
		var repository = (AnalysisInvalidationRepository) proxy(new AnalysisInvalidationRepository(new JdbcTemplate(data)), manager, true);
		var service = (AnalysisInvalidationService) proxy(new AnalysisInvalidationServiceImpl(repository), manager, false);
		var gateway = (AnalysisInvalidationGateway) proxy(new CompanyAnalysisInvalidationGateway(service), manager, false);
		var factory = new DefaultListableBeanFactory();
		factory.registerSingleton("companyAnalysisInvalidationGateway", gateway);
		invalidator = new AnalysisInvalidator(factory.getBeanProvider(AnalysisInvalidationGateway.class), true);
	}

	static Object proxy(Object target, PlatformTransactionManager manager, boolean targetClass) {
		var advice = new TransactionInterceptor();
		advice.setTransactionManager(manager);
		advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
		var factory = new ProxyFactory(target);
		factory.setProxyTargetClass(targetClass);
		factory.addAdvice(advice);
		return factory.getProxy();
	}

	static Connection connect() throws SQLException {
		return DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
	}

	@BeforeEach void threads() { pool = Executors.newCachedThreadPool(); }

	@AfterEach void stopThreads() { pool.shutdownNow(); }

	// ---- 1. 세 진입 경로 동시 경합 ----

	/**
	 * 첫 관리자 연결(기업 먼저 잠금 → 무효화)과 정리 작업(무효화 → 기업 잠금)이 같은 정리 대기 ID로 엇갈리고, 그 사이 BE2 공고 취소가
	 * 같은 분석의 공고·판을 잡고 기업을 기다린다.
	 * <ul>
	 *   <li>V202611122200_03 전에는 무효화 ID advisory를 기업 행보다 먼저 잡아 앞의 두 TX가 반드시 교착(40P01)했다 → 이제 기업 범위 대상은
	 *       기업 행을 먼저 잠가 정리 작업이 첫 관리자 연결 뒤에 줄을 선다.</li>
	 *   <li>기업 정리의 내용 비우기가 같은 TX에서 분석 행을 두 번째로 고칠 때 FK 확인(opportunity_revision KEY SHARE)을 하는데, 공고 취소의
	 *       판 잠금이 이제 FOR NO KEY UPDATE라 막지 않는다(전에는 FOR UPDATE라 교착).</li>
	 * </ul>
	 * 교착 없이 세 TX가 모두 끝나고(교착 통계 변화 없음), 겹친 분석은 정확히 한 번 무효화되며, 같은 정리 대기 ID는 처음 결과를 받고,
	 * 무효화 기록·추천 변경은 중복되지 않는다. 다른 기업 게시는 그대로다.
	 */
	@Test void 세_진입_경로가_겹친_분석을_동시에_무효화해도_교착_없이_분석은_한_번만_무효화된다()
		throws Exception {
		Scenario overlap = published(scenario());
		Scenario untouched = published(scenario());
		UUID pending = UUID.randomUUID();
		Instant due = OBSERVED.minus(1, ChronoUnit.DAYS);
		long deadlocksBefore = deadlocks();
		var noticeEntered = new CountDownLatch(1);
		var releaseNotice = new CountDownLatch(1);
		var companyLocked = new CountDownLatch(1);
		var invalidateNow = new CountDownLatch(1);

		// BE2 공고 취소: 공고·신청 단위를 FOR UPDATE로 잡은 채 BE3 무효화 직전에 멈춘다
		var notice = async(() -> tx.execute(st -> cancel(overlap, pausingBefore(noticeEntered, releaseNotice))));
		await(noticeEntered);
		// 첫 관리자 연결(beforeFirstAdmin): 기업 행 먼저
		var firstAdmin = async(() -> tx.execute(st -> {
			lockCompany(overlap.company());
			companyLocked.countDown();
			await(invalidateNow);
			return invalidator.invalidate(abandon(overlap.company(), pending, due));
		}));
		await(companyLocked);
		// 정리 작업: 무효화 ID advisory를 잡은 뒤 함수 안에서 기업 행을 기다린다
		var job = async(() -> tx.execute(st -> {
			Long count = invalidator.invalidate(abandon(overlap.company(), pending, due));
			lockCompany(overlap.company());
			return count;
		}));
		awaitLockWaits("sp_invalidate_analyses", 1);
		// 공고 취소도 무효화 함수에 들어가 판을 FOR UPDATE로 잡고 기업 행을 기다린다
		releaseNotice.countDown();
		awaitLockWaits("sp_invalidate_analyses", 2);
		invalidateNow.countDown();

		List<Throwable> failures = new ArrayList<>();
		List<Long> companyResults = new ArrayList<>();
		for (var path : List.of(firstAdmin, job)) {
			Long result = outcome(path, failures);
			if (result != null) companyResults.add(result);
		}
		boolean noticeDone = outcome(notice, failures) != null;
		assertThat(failures).as("V202611122200_03: 세 TX 모두 교착 없이 끝난다").isEmpty();
		assertThat(deadlocks()).as("교착 통계 변화 없음").isEqualTo(deadlocksBefore);

		// 끊긴 쪽 재시도: 정리(같은 정리 대기 ID)는 처음 결과를, 공고 취소는 새 사건으로 다시 반영한다
		for (int i = companyResults.size(); i < 2; i++) companyResults.add(abandonInNewTx(overlap.company(), pending, due));
		if (!noticeDone)
			assertThat(tx.execute(st -> cancel(overlap, gateway())).status()).isEqualTo(NoticeCancellationService.Status.CANCELLED);

		assertThat(companyResults).as("같은 정리 대기 ID는 같은 결과").containsOnly(companyResults.get(0));
		assertInvalidatedOnce(overlap);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_invalidations WHERE id=?", Long.class, pending)).isEqualTo(1L);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_invalidations WHERE target_id=?", Long.class,
			overlap.unit().toString())).as("커밋된 공고 취소 무효화는 하나").isEqualTo(1L);
		assertThat(jdbc.queryForObject("SELECT content_purged_at IS NOT NULL FROM company_opportunity_analyses WHERE id=?",
			Boolean.class, overlap.analysis())).isTrue();
		assertThat(jdbc.queryForObject("SELECT record_status FROM opportunity WHERE id=?", String.class, overlap.unit())).isEqualTo("CANCELLED");
		assertThat(publication(untouched)).containsEntry("publication_status", "VISIBLE");
	}

	/**
	 * 고친 결함(V202611102330_03 내용 비우기 × NOTICE 무효화 잠금, V202611122200_03에서 수정): BE2 공고 취소가 무효화 함수 안에서
	 * 공고·판을 잡고 기업 행을 기다리는 동안, 기업 행을 먼저 잡은 BE1 정리(첫 관리자 연결)가 COMPANY_ABANDONED 무효화를 부르면 내용 비우기
	 * UPDATE가 같은 TX에서 이미 고친 분석 행을 다시 고치며 FK 확인(opportunity_revision FOR KEY SHARE)을 한다. 판 잠금이 FOR UPDATE였을 때는
	 * 여기서 교착했고, 이제 FOR NO KEY UPDATE라 기다리지 않는다. 정리가 먼저 끝나고 공고 취소는 그 뒤 이미 무효화된 분석을 다시 세지 않는다.
	 */
	@Test void 공고_취소가_판을_잡고_기업을_기다리는_동안_기업_먼저_정리가_내용을_비워도_교착하지_않는다() throws Exception {
		Scenario s = published(scenario());
		UUID pending = UUID.randomUUID();
		long deadlocksBefore = deadlocks();
		var companyLocked = new CountDownLatch(1);
		var invalidateNow = new CountDownLatch(1);
		var firstAdmin = async(() -> tx.execute(st -> {
			lockCompany(s.company());
			companyLocked.countDown();
			await(invalidateNow);
			return invalidator.invalidate(abandon(s.company(), pending, OBSERVED));
		}));
		await(companyLocked);
		var notice = async(() -> tx.execute(st -> cancel(s, gateway())));
		awaitLockWaits("sp_invalidate_analyses", 1);
		invalidateNow.countDown();

		List<Throwable> failures = new ArrayList<>();
		Long companyResult = outcome(firstAdmin, failures);
		boolean noticeDone = outcome(notice, failures) != null;
		assertThat(failures).as("V202611122200_03: 교착 없음").isEmpty();
		assertThat(deadlocks()).isEqualTo(deadlocksBefore);

		if (companyResult == null) assertThat(abandonInNewTx(s.company(), pending, OBSERVED)).isZero();
		if (!noticeDone) assertThat(tx.execute(st -> cancel(s, gateway())).status()).isEqualTo(NoticeCancellationService.Status.CANCELLED);
		assertInvalidatedOnce(s);
		assertThat(jdbc.queryForObject("SELECT content_purged_at IS NOT NULL FROM company_opportunity_analyses WHERE id=?",
			Boolean.class, s.analysis())).isTrue();
	}

	/**
	 * 정리 작업이 먼저 무효화와 기업 잠금을 끝내고 커밋 전이면, 첫 관리자 연결은 기업 행에서, 공고 취소는 무효화 함수 안(판 잠금)에서
	 * 기다린다(교착 없음). 정리 작업이 커밋하면 첫 관리자 연결은 같은 ID로 처음 결과를 받고, 공고 취소는 이미 무효화된 분석을 건드리지 않는다.
	 */
	@Test void 정리_작업이_먼저_잠그면_첫_관리자_연결과_공고_취소는_기다렸다가_교착_없이_같은_결과로_끝난다() throws Exception {
		Scenario overlap = published(scenario());
		Scenario untouched = published(scenario());
		UUID pending = UUID.randomUUID();
		Instant due = OBSERVED.minus(1, ChronoUnit.DAYS);
		long deadlocksBefore = deadlocks();
		var jobLocked = new CountDownLatch(1);
		var commitJob = new CountDownLatch(1);

		var job = async(() -> tx.execute(st -> {
			Long count = invalidator.invalidate(abandon(overlap.company(), pending, due));
			lockCompany(overlap.company());
			jobLocked.countDown();
			await(commitJob);
			return count;
		}));
		await(jobLocked);
		var notice = async(() -> tx.execute(st -> cancel(overlap, gateway())));
		awaitLockWaits("sp_invalidate_analyses", 1);
		var firstAdmin = async(() -> tx.execute(st -> {
			lockCompany(overlap.company());
			return invalidator.invalidate(abandon(overlap.company(), pending, due));
		}));
		awaitLockWaits("FROM companies WHERE id", 1);
		commitJob.countDown();

		assertThat(job.get(30, TimeUnit.SECONDS)).isEqualTo(1L);
		assertThat(firstAdmin.get(30, TimeUnit.SECONDS)).as("같은 정리 대기 ID는 처음 결과").isEqualTo(1L);
		assertThat(notice.get(30, TimeUnit.SECONDS).status()).isEqualTo(NoticeCancellationService.Status.CANCELLED);
		assertThat(deadlocks()).isEqualTo(deadlocksBefore);

		assertInvalidatedOnce(overlap);
		assertThat(jdbc.queryForMap("SELECT invalidation_id,invalidation_reason FROM company_opportunity_analyses WHERE id=?", overlap.analysis()))
			.containsEntry("invalidation_id", pending).containsEntry("invalidation_reason", "COMPANY_ABANDONED");
		assertThat(jdbc.queryForObject("""
			SELECT invalidated_analysis_count FROM analysis_invalidations WHERE reason='NOTICE_CANCELLED' AND target_id=?""",
			Integer.class, overlap.unit().toString())).as("공고 취소는 이미 무효화된 분석을 다시 세지 않는다").isZero();
		assertThat(publication(untouched)).containsEntry("publication_status", "VISIBLE");
	}

	// ---- 2. 최종화와의 경합 ----

	/**
	 * 최종화가 게시를 커밋하기 전 정리 작업이 기업 행에서 기다린다. V202611122200_03부터 기업 범위 무효화는 기업 행을 대상 계산보다 먼저
	 * 잠그므로, 최종화가 커밋한 뒤 늘어난 대상(방금 게시된 분석)을 처음부터 보고 한 번에 무효화한다(전에는 40001 전체 롤백 뒤 재시도).
	 */
	@Test void 열린_최종화_뒤의_기업_정리는_기다렸다가_방금_게시된_분석까지_한_번에_무효화한다() throws Exception {
		Scenario s = scenario();
		UUID pending = UUID.randomUUID();
		try (Connection finalizer = connect()) {
			finalizer.setAutoCommit(false);
			assertThat(call(finalizer, s)).isEqualTo("PUBLISHED");
			var job = async(() -> tx.execute(st -> {
				Long count = invalidator.invalidate(abandon(s.company(), pending, OBSERVED));
				lockCompany(s.company());
				return count;
			}));
			awaitLockWaits("sp_invalidate_analyses", 1);
			finalizer.commit();
			assertThat(job.get(30, TimeUnit.SECONDS)).as("방금 게시된 분석까지 센다").isEqualTo(1L);
		}
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_invalidations WHERE id=?", Long.class, pending)).isEqualTo(1L);
		assertInvalidatedOnce(s);
		// 같은 ID 재시도는 처음 결과를 그대로 받는다
		assertThat(abandonInNewTx(s.company(), pending, OBSERVED)).isEqualTo(1L);
	}

	/**
	 * 기업 정리가 먼저 열려 있으면 최종화는 기업 행에서 기다렸다가, 정리된(비운) 분석을 게시하지 않는다. 거절 근거는 내용 비우기로 빈
	 * 고정 입력(ADOPTION_INPUT_MISSING)이다. 최종화는 취소된 분석 항목·content_purged_at을 따로 보지 않는다(보고).
	 */
	@Test void 열린_기업_정리_뒤의_최종화는_기다렸다가_게시하지_않는다() throws Exception {
		Scenario s = scenario();
		var locked = new CountDownLatch(1);
		var commit = new CountDownLatch(1);
		var job = async(() -> tx.execute(st -> {
			Long count = invalidator.invalidate(abandon(s.company(), UUID.randomUUID(), OBSERVED));
			lockCompany(s.company());
			locked.countDown();
			await(commit);
			return count;
		}));
		await(locked);
		try (Connection finalizer = connect()) {
			finalizer.setAutoCommit(false);
			var publish = CompletableFuture.supplyAsync(() -> call(finalizer, s), pool);
			awaitLockWaits("sp_finalize_analysis", 1);
			commit.countDown();
			assertThat(job.get(30, TimeUnit.SECONDS)).as("게시 전이라 무효화한 분석은 없다").isZero();
			assertThatThrownBy(() -> publish.get(30, TimeUnit.SECONDS)).hasMessageContaining("ADOPTION_INPUT_MISSING");
			finalizer.rollback();
		}
		assertThat(s.recommendations()).isZero();
		assertThat(s.analysisRow()).containsEntry("analysis_status", "RUNNING");
		assertThat(jdbc.queryForObject("SELECT content_purged_at IS NOT NULL FROM company_opportunity_analyses WHERE id=?",
			Boolean.class, s.analysis())).isTrue();
	}

	/** 최종화가 공고를 FOR SHARE로 잡고 있으면 BE2 공고 취소는 기다렸다가, 커밋된 게시를 NOTICE 무효화로 내린다. */
	@Test void 열린_최종화_뒤의_공고_취소는_기다렸다가_게시를_내린다() throws Exception {
		Scenario s = scenario();
		try (Connection finalizer = connect()) {
			finalizer.setAutoCommit(false);
			assertThat(call(finalizer, s)).isEqualTo("PUBLISHED");
			var notice = async(() -> tx.execute(st -> cancel(s, gateway())));
			awaitLockWaits("FROM opportunity", 1);
			finalizer.commit();
			assertThat(notice.get(30, TimeUnit.SECONDS).status()).isEqualTo(NoticeCancellationService.Status.CANCELLED);
		}
		assertInvalidatedOnce(s);
		assertThat(publication(s)).containsEntry("block_reason", "NOTICE_CANCELLED");
	}

	/** BE2 공고 취소가 먼저 열려 있으면 최종화는 공고에서 기다렸다가 취소된 공고를 게시하지 않는다. */
	@Test void 열린_공고_취소_뒤의_최종화는_기다렸다가_취소된_공고를_게시하지_않는다() throws Exception {
		Scenario s = scenario();
		var invalidated = new CountDownLatch(1);
		var commit = new CountDownLatch(1);
		var notice = async(() -> tx.execute(st -> cancel(s, pausingAfter(invalidated, commit))));
		await(invalidated);
		try (Connection finalizer = connect()) {
			finalizer.setAutoCommit(false);
			var publish = CompletableFuture.supplyAsync(() -> call(finalizer, s), pool);
			awaitLockWaits("sp_finalize_analysis", 1);
			commit.countDown();
			assertThat(notice.get(30, TimeUnit.SECONDS).status()).isEqualTo(NoticeCancellationService.Status.CANCELLED);
			assertThatThrownBy(() -> publish.get(30, TimeUnit.SECONDS)).hasMessageContaining("Notice is not ACTIVE");
			finalizer.rollback();
		}
		assertThat(s.recommendations()).isZero();
		assertThat(s.analysisRow()).containsEntry("analysis_status", "RUNNING");
	}

	// ---- 3. 호출 쪽 TX 전체 롤백 ----

	/**
	 * BE1 정리 TX가 BE3 무효화(내용 비우기 포함) 뒤 기업 잠금 이후 단계에서 실패하면 BE3 쪽 변경도 모두 되돌아간다:
	 * 무효화 기록·유효성·추천 차단·내용 비우기·추천 변경·대기 항목 취소. 같은 ID 재시도는 남은 기록 없이 처음부터 반영된다.
	 */
	@Test void 기업_정리_TX가_뒤에서_실패하면_무효화와_내용_비우기가_모두_되돌아가고_재시도는_처음부터_반영된다() {
		Scenario s = published(scenario());
		UUID queued = queuedItem(s);
		UUID pending = UUID.randomUUID();
		Map<String, Object> before = snapshot(s);

		assertThatThrownBy(() -> tx.executeWithoutResult(st -> {
			assertThat(invalidator.invalidate(abandon(s.company(), pending, OBSERVED))).isEqualTo(1L);
			lockCompany(s.company());
			assertThat(publication(s)).containsEntry("publication_status", "BLOCKED");
			throw new IllegalStateException("정리 뒤 단계 실패");
		})).hasMessage("정리 뒤 단계 실패");

		assertThat(snapshot(s)).isEqualTo(before);
		assertThat(jdbc.queryForObject("SELECT item_status FROM analysis_job_items WHERE id=?", String.class, queued)).isEqualTo("QUEUED");

		assertThat(abandonInNewTx(s.company(), pending, OBSERVED)).isEqualTo(1L);
		assertInvalidatedOnce(s);
		assertThat(jdbc.queryForObject("SELECT item_status FROM analysis_job_items WHERE id=?", String.class, queued)).isEqualTo("CANCELLED");
	}

	/** BE2 취소 TX가 BE3 무효화 뒤 실패하면 취소 사건·공고 상태·무효화가 함께 되돌아가고, 재시도가 반영한다. */
	@Test void 공고_취소_TX가_뒤에서_실패하면_취소와_무효화가_함께_되돌아간다() {
		Scenario s = published(scenario());
		Map<String, Object> before = snapshot(s);

		assertThatThrownBy(() -> tx.executeWithoutResult(st -> {
			assertThat(cancel(s, gateway()).status()).isEqualTo(NoticeCancellationService.Status.CANCELLED);
			assertThat(publication(s)).containsEntry("publication_status", "BLOCKED");
			throw new IllegalStateException("수집 페이지 뒤 단계 실패");
		})).hasMessage("수집 페이지 뒤 단계 실패");

		assertThat(snapshot(s)).isEqualTo(before);
		assertThat(jdbc.queryForObject("SELECT record_status FROM opportunity WHERE id=?", String.class, s.unit())).isEqualTo("ACTIVE");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM notice_cancellation_events e JOIN opportunity_revision r ON r.opportunity_id=e.opportunity_id
			WHERE r.id=?""", Long.class, s.parentRevision())).isZero();

		assertThat(tx.execute(st -> cancel(s, gateway())).status()).isEqualTo(NoticeCancellationService.Status.CANCELLED);
		assertInvalidatedOnce(s);
	}

	/**
	 * 기업 행을 먼저 잠근 BE1 TX(첫 관리자 연결)에서 무효화가 실패하면(같은 ID·다른 요청) 호출자가 예외를 잡고 계속해도 커밋되지 않는다.
	 * 앞서 쓴 BE1 변경과 BE3 쪽 변경이 모두 남지 않는다.
	 */
	@Test void 기업_먼저_잠근_TX에서_무효화가_실패하면_예외를_잡아도_전체가_커밋되지_않는다() {
		Scenario s = published(scenario());
		UUID pending = UUID.randomUUID();
		// 다른 기업에서 이미 쓴 ID(다른 요청)를 다시 보내면 BE3가 거절한다
		Scenario elsewhere = scenario();
		assertThat(abandonInNewTx(elsewhere.company(), pending, OBSERVED)).isZero();
		Map<String, Object> before = snapshot(s);
		UUID member = UUID.randomUUID(), user = UUID.randomUUID();

		assertThatThrownBy(() -> tx.executeWithoutResult(st -> {
			lockCompany(s.company());
			jdbc.update("""
				INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
				VALUES(?,?,'example.test','Admin','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
			jdbc.update("INSERT INTO company_members(id,user_id,company_id,company_role,connection_status) VALUES(?,?,?,'ADMIN_CANDIDATE','AFFILIATION_IN_PROGRESS')",
				member, user, s.company());
			assertThatThrownBy(() -> invalidator.invalidate(abandon(s.company(), pending, OBSERVED)))
				.isInstanceOfSatisfying(BusinessException.class,
					e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.ANALYSIS_INVALIDATION_FAILED));
		})).isInstanceOf(UnexpectedRollbackException.class);

		assertThat(snapshot(s)).isEqualTo(before);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_members WHERE id=?", Long.class, member)).isZero();
	}

	// ---- 도우미 ----

	static Scenario published(Scenario s) {
		assertThat(s.finalize("analysis:" + s.analysis() + ":1")).isEqualTo("PUBLISHED");
		return s;
	}

	static AnalysisInvalidation abandon(UUID company, UUID pending, Instant due) {
		return new AnalysisInvalidation(pending, "COMPANY_ABANDONED", company,
			new AnalysisInvalidation.Target("COMPANY", company.toString()), due);
	}

	/** 별도 TX(재시도·선행 요청)에서 기업 정리 무효화만 부르고 커밋한다. */
	static Long abandonInNewTx(UUID company, UUID pending, Instant due) {
		Long count = tx.execute(st -> invalidator.invalidate(abandon(company, pending, due)));
		return count;
	}

	static void lockCompany(UUID company) {
		jdbc.queryForObject("SELECT id FROM companies WHERE id=? FOR UPDATE", UUID.class, company);
	}

	static JdbcNoticeInvalidationGateway gateway() {
		return new JdbcNoticeInvalidationGateway(new NamedParameterJdbcTemplate(data));
	}

	/** BE3 무효화 함수에 들어가기 직전에 멈추는 BE2 연결(공고·신청 단위 잠금은 이미 잡혀 있다). */
	static NoticeInvalidationGateway pausingBefore(CountDownLatch entered, CountDownLatch release) {
		var real = gateway();
		return new NoticeInvalidationGateway() {
			@Override public int invalidate(Invalidation request) {
				entered.countDown();
				await(release);
				return real.invalidate(request);
			}
			@Override public boolean hasInvalidationTargets(UUID unitId) { return real.hasInvalidationTargets(unitId); }
		};
	}

	/** BE3 무효화를 마친 뒤 커밋 전에 멈추는 BE2 연결. */
	static NoticeInvalidationGateway pausingAfter(CountDownLatch invalidated, CountDownLatch release) {
		var real = gateway();
		return new NoticeInvalidationGateway() {
			@Override public int invalidate(Invalidation request) {
				int count = real.invalidate(request);
				invalidated.countDown();
				await(release);
				return count;
			}
			@Override public boolean hasInvalidationTargets(UUID unitId) { return real.hasInvalidationTargets(unitId); }
		};
	}

	/** 실제 BE2 취소 서비스(켜짐)로 시나리오 공고의 공식 취소를 반영한다. 호출자 TX 안에서 부른다. */
	static NoticeCancellationService.Outcome cancel(Scenario s, NoticeInvalidationGateway gateway) {
		String noticeNo = jdbc.queryForObject("SELECT source_record_key FROM opportunity WHERE id=?", String.class, s.unit());
		Map<String, Object> fields = new LinkedHashMap<>();
		fields.put("bidNtceNo", noticeNo);
		fields.put("bidNtceOrd", "000");
		fields.put("bidNtceNm", "취소 경합 시험");
		fields.put("ntceKindNm", "취소공고");
		var judgment = NoticeCancellationJudge.judge(ObservedServiceNotice.from(MAPPER.convertValue(fields, ServiceNoticeItem.class)));
		UUID apiCall = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO api_call(id,source_system,service_name,operation_name,schema_version,adapter_version,mapping_version,policy_version,
			    request_params_json,request_scope_json,requested_at,call_status,response_availability,response_metadata_json)
			VALUES(?,'G2B','BidPublicInfoService','getBidPblancListInfoServc','v1','v1','v1','v1','{}','{}',now(),'IN_PROGRESS','NOT_STORED','{}')""",
			apiCall);
		var factory = new DefaultListableBeanFactory();
		factory.registerSingleton("noticeInvalidationGateway", gateway);
		var service = new NoticeCancellationService(new NamedParameterJdbcTemplate(data),
			factory.getBeanProvider(NoticeInvalidationGateway.class), true);
		return service.cancel(judgment, OBSERVED, new NoticeCancellationService.Source(apiCall, 0, sha256(noticeNo)));
	}

	static String sha256(String value) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}

	/** 같은 기업에 아직 실행 전인 분석 항목 하나(기업 정리가 취소해야 하는 대상). */
	static UUID queuedItem(Scenario s) {
		UUID job = UUID.randomUUID(), item = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO analysis_jobs(id,company_id,data_basis,trigger_type,application_context_json,application_context_hash,rules_version,requested_at)
			SELECT ?,company_id,data_basis,trigger_type,application_context_json,application_context_hash,rules_version,now() FROM analysis_jobs WHERE id=?""",
			job, s.job());
		jdbc.update("""
			INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,request_sequence)
			VALUES(?,?,?,?,'COMPANY_SHARED',2)""", item, job, s.company(), s.unit());
		return item;
	}

	static Map<String, Object> publication(Scenario s) {
		return jdbc.queryForMap("SELECT publication_status,block_reason FROM current_recommendations WHERE analysis_id=?", s.analysis());
	}

	/** 무효화가 바꾸는 BE3 쪽 상태 전체(분석·현재 추천·하위 결과·추천 변경·무효화 기록·분석 항목). */
	static Map<String, Object> snapshot(Scenario s) {
		Map<String, Object> state = new LinkedHashMap<>(jdbc.queryForMap("""
			SELECT a.current_validity,a.invalidation_id,a.invalidation_reason,a.invalidated_at,a.content_purged_at,a.fixed_input_json::text fixed,
			       a.model_output_json::text output,a.result_summary_json::text summary,a.primary_reason,a.recommendation_reason,
			       cr.publication_status,cr.block_reason,cr.blocked_at
			FROM company_opportunity_analyses a JOIN current_recommendations cr ON cr.analysis_id=a.id WHERE a.id=?""", s.analysis()));
		state.put("results", jdbc.queryForList("SELECT reason_text||'|'||missing_information_json::text FROM requirement_results WHERE analysis_id=? ORDER BY id",
			String.class, s.analysis()));
		state.put("changes", jdbc.queryForList("""
			SELECT id::text||'|'||change_type||'|'||change_reason||'|'||coalesce(diff_json::text,'-') FROM recommendation_changes
			WHERE company_id=? ORDER BY id""", String.class, s.company()));
		state.put("invalidations", jdbc.queryForObject("SELECT count(*) FROM analysis_invalidations WHERE company_id=? OR target_id=?",
			Long.class, s.company(), s.unit().toString()));
		state.put("items", jdbc.queryForList("SELECT id::text||'|'||item_status FROM analysis_job_items WHERE company_id=? ORDER BY id",
			String.class, s.company()));
		return state;
	}

	/**
	 * 분석이 정확히 한 번 무효화됐다: 유효성 INVALIDATED, 현재 추천 BLOCKED(같은 사유), 그 분석을 센 무효화 기록은 하나(분석이 가리키는 기록)이고
	 * 그 분석에 대한 추천 변경은 최초 게시 하나뿐이다(무효화는 변경 행을 더하지 않는다).
	 */
	static void assertInvalidatedOnce(Scenario s) {
		Map<String, Object> row = jdbc.queryForMap("""
			SELECT a.current_validity,a.invalidation_id,a.invalidation_reason,cr.publication_status,cr.block_reason
			FROM company_opportunity_analyses a JOIN current_recommendations cr ON cr.analysis_id=a.id WHERE a.id=?""", s.analysis());
		assertThat(row).containsEntry("current_validity", "INVALIDATED").containsEntry("publication_status", "BLOCKED")
			.containsEntry("block_reason", row.get("invalidation_reason"));
		assertThat(jdbc.queryForObject("SELECT invalidated_analysis_count FROM analysis_invalidations WHERE id=?", Integer.class,
			row.get("invalidation_id"))).isEqualTo(1);
		assertThat(jdbc.queryForObject("""
			SELECT coalesce(sum(invalidated_analysis_count),0) FROM analysis_invalidations
			WHERE company_id=? OR target_id=?""", Long.class, s.company(), s.unit().toString()))
			.as("겹친 무효화가 모두 끝나도 이 분석은 한 번만 센다").isEqualTo(1L);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM recommendation_changes WHERE new_analysis_id=?", Long.class, s.analysis()))
			.isEqualTo(1L);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM current_recommendations WHERE analysis_id=?", Long.class, s.analysis()))
			.isEqualTo(1L);
	}

	/** 끝난 TX의 결과. 실패했으면 원인을 모으고 null. */
	static <T> T outcome(CompletableFuture<T> path, List<Throwable> failures) throws Exception {
		try {
			return path.get(30, TimeUnit.SECONDS);
		} catch (ExecutionException e) {
			failures.add(e.getCause());
			return null;
		}
	}

	/**
	 * 교착 희생 TX의 예외. BE1 경로는 원인을 숨기고 503 ANALYSIS_INVALIDATION_FAILED만 올리므로(AnalysisInvalidator) 원인은 교착 통계로
	 * 맞춰 보고, BE2 경로는 PostgreSQL 교착 예외가 그대로 올라온다.
	 */
	static void assertDeadlockVictim(Throwable failure) {
		if (failure instanceof BusinessException business) {
			assertThat(business.getErrorCode()).isEqualTo(CommonErrorCode.ANALYSIS_INVALIDATION_FAILED);
		} else {
			assertThat(failure).isInstanceOf(PessimisticLockingFailureException.class).hasMessageContaining("deadlock detected");
		}
	}

	<T> CompletableFuture<T> async(Supplier<T> work) {
		return CompletableFuture.supplyAsync(work, pool);
	}

	static void await(CountDownLatch latch) {
		try {
			if (!latch.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("latch timeout");
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	/** 쿼리 문구가 들어간 다른 연결이 잠금을 기다리는 것을 본다(고정 sleep 대신 pg_stat_activity를 짧게 폴링). */
	static void awaitLockWaits(String queryPart, int atLeast) {
		long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
		while (System.nanoTime() < until) {
			Long waiting = jdbc.queryForObject("""
				SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND pid<>pg_backend_pid()
				  AND wait_event_type='Lock' AND query LIKE ?""", Long.class, "%" + queryPart + "%");
			if (waiting != null && waiting >= atLeast) return;
			LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(20));
		}
		fail("잠금 대기를 보지 못했습니다: " + queryPart + " x" + atLeast);
	}

	static long deadlocks() {
		return jdbc.queryForObject("SELECT deadlocks FROM pg_stat_database WHERE datname=current_database()", Long.class);
	}

	/** 교착 통계는 끊긴 연결이 쉬는 동안 반영되므로 잠깐 기다린다. */
	static void awaitDeadlocks(long expected) {
		long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
		while (System.nanoTime() < until) {
			if (deadlocks() >= expected) {
				assertThat(deadlocks()).isEqualTo(expected);
				return;
			}
			LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
		}
		fail("교착 통계가 %d가 되지 않았습니다(지금 %d)".formatted(expected, deadlocks()));
	}
}
