package a509.sai42.analysis.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import a509.sai42.analysis.api.AnalysisDetailResult;
import a509.sai42.analysis.api.AnalysisQueryApi;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.llm.application.NoticeExtractionApproval;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline;
import a509.sai42.analysis.worker.AnalysisWorker;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.structuring.NoticeAdoptionService;
import a509.sai42.notice.structuring.NoticeResultSetStore;
import a509.sai42.notice.structuring.PostprocessResponseValidator;
import a509.sai42.notice.structuring.PostprocessResultStore;
import a509.sai42.recommendation.dto.RecommendationFilters;
import a509.sai42.recommendation.dto.response.RecommendationCardResponse;
import a509.sai42.recommendation.service.RecommendationListQueryService;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 운영 분석 경로 종단 시험(설계안 11-12 5절 "7번 Spring 종단 시험"). 운영과 같은 스위치를 모두 켠 실제 컨텍스트에서
 * 대기열 항목 하나를 {@link AnalysisWorker#poll()}로 처리한다:
 * 점유 → 입력 고정(봉투 해시, BE2 고정 입력·정형 제한 포트) → 1단계 추출(GMS) → 추출 승인 조립(BE2 대응 + BE3 운영 조립기) →
 * 분류·계획·채점(GMS, 원장 CALL) → 9.6(AI 준비 → GMS → AI 후처리, 원장 TASK_MATCH) → 결과 저장 → {@code sp_finalize_analysis} → 8.1·8.2.
 * <ul>
 *   <li>외부(GMS·AI)는 {@link FakeExternalServers}가 127.0.0.1 HTTP로 받는다. 유료 호출은 없고 호출 종류마다 횟수를 센다.</li>
 *   <li>원장 연결 세 개는 시험 DB에 확정 역할 이름(LOGIN)으로 접속한다(앱 연결과 별도, 원장 설정 함수로 권한을 연다).</li>
 *   <li>BE2 공고는 실제 BE2 쓰기 경로({@link E2eNoticeFixture}), BE1 기업은 BE1 조회 서비스가 읽는 표({@link E2eCompanyFixture})로 만든다.</li>
 *   <li>분류 응답은 BE3 서버 판정과 같아야 한다(010 규칙). 판정은 프롬프트에 없으므로 추출 승인 빈을 감싸(통과만 하는 spy)
 *       운영 조립기가 만든 판정을 대역에 넘긴다.</li>
 * </ul>
 */
@IntegrationTest
@Import(OperationalPipelineEndToEndTest.LedgerConnections.class)
class OperationalPipelineEndToEndTest {

	static final FakeExternalServers SERVERS = new FakeExternalServers();
	static final String LEDGER_PASSWORD = "e2e-ledger-password";
	static final List<String> LEDGER_ROLES = List.of("sai42_be3_llm_worker", "sai42_be3_llm_recovery", "sai42_be3_llm_cost_approval");
	/** 시험 전용 기술 분야(TEST_AI, testmigration V209912310002). */
	static final UUID TEST_AI_FIELD = UUID.fromString("00000000-0000-4000-8000-0000000000f1");
	/** BE2 v3 채택 표본과 같은 v5.1 FINAL 사례: 실적(5억 이상·3년·공동실적 조건부)과 참가 제한용 규모(소기업). */
	static final String PERFORMANCE_CASE = "performance-joint-conditional", SIZE_CASE = "size-small";
	static final String CONTEXT = "{\"schema_version\":1,\"application_role\":\"PARTICIPATING_COMPANY\",\"application_scope\":\"SINGLE\"}";

	@DynamicPropertySource
	static void operationalSwitches(DynamicPropertyRegistry registry) {
		// 운영 개방과 같은 스위치(3단계·파이프라인·LLM·추출·9.6·워커·복구·후처리 재개·BE2 후보 대응)
		registry.add("sai42.analysis.llm.three-stage.enabled", () -> "true");
		registry.add("sai42.analysis.llm.pipeline.enabled", () -> "true");
		registry.add("sai42.analysis.llm.enabled", () -> "true");
		registry.add("sai42.analysis.llm.base-url", SERVERS::gmsBaseUrl);
		registry.add("sai42.analysis.llm.path", () -> "/chat/completions");
		registry.add("sai42.analysis.llm.api-key", () -> FakeExternalServers.API_KEY);
		registry.add("sai42.analysis.llm.model", () -> FakeExternalServers.MODEL);
		registry.add("sai42.analysis.llm.timeout", () -> "20s");
		registry.add("sai42.analysis.llm.extraction.enabled", () -> "true");
		registry.add("sai42.analysis.llm.extraction.allowed-file-hosts", () -> "files.e2e.test");
		registry.add("sai42.file-storage.signed-url-base", () -> "https://files.e2e.test");
		registry.add("sai42.analysis.task-match.enabled", () -> "true");
		registry.add("sai42.analysis.task-match.base-url", SERVERS::aiBaseUrl);
		registry.add("sai42.analysis.task-match.internal-token", () -> FakeExternalServers.INTERNAL_TOKEN);
		registry.add("sai42.analysis.task-match.timeout", () -> "20s");
		registry.add("sai42.analysis.task-match.postprocess-resume.enabled", () -> "true");
		registry.add("sai42.analysis-worker.enabled", () -> "true");
		registry.add("sai42.analysis-recovery.enabled", () -> "true");
		registry.add("sai42.notice.candidate-mapping.enabled", () -> "true");
		// 원장 점유는 허용 최소값(30초): 복구 시나리오가 첫 송신 점유가 끝나기를 기다린다
		registry.add("sai42.analysis.ledger.lease-seconds", () -> "30");
		String[] kinds = {"worker", "recovery", "cost-approval"};
		for (int i = 0; i < kinds.length; i++) {
			String role = LEDGER_ROLES.get(i);
			registry.add("sai42.analysis.ledger." + kinds[i] + ".username", () -> role);
			registry.add("sai42.analysis.ledger." + kinds[i] + ".password", () -> LEDGER_PASSWORD);
		}
	}

	/** 원장 연결 주소는 시험 DB 컨테이너 주소다(컨테이너 빈에서 받는다). */
	@TestConfiguration(proxyBeanMethods = false)
	static class LedgerConnections {
		@Bean
		DynamicPropertyRegistrar be3LedgerJdbcUrls(PostgreSQLContainer postgres) {
			return registry -> {
				for (String kind : List.of("worker", "recovery", "cost-approval")) {
					registry.add("sai42.analysis.ledger." + kind + ".jdbc-url", postgres::getJdbcUrl);
				}
			};
		}
	}

	@AfterAll
	static void stopServers() {
		SERVERS.close();
	}

	@MockitoSpyBean
	NoticeExtractionApproval approval;

	/** 진단 전용 spy: 워커가 항목을 보류·실패로 닫을 때의 원인을 실패 메시지에 싣는다(동작은 바꾸지 않는다). */
	@MockitoSpyBean
	AnalysisExecutionPipeline pipeline;
	final List<Throwable> failures = new java.util.concurrent.CopyOnWriteArrayList<>();

	@Autowired AnalysisWorker worker;
	@Autowired RecommendationListQueryService recommendations;
	@Autowired AnalysisQueryApi analyses;
	@Autowired JdbcTemplate jdbc;
	@Autowired TransactionTemplate tx;
	@Autowired JsonMapper json;
	@Autowired FileStorage storage;
	@Autowired QualityTransitionService transitions;
	@Autowired DocumentProcessingRunRecorder recorder;
	@Autowired NoticeParseResultStore parseStore;
	@Autowired NoticeResultSetStore setStore;
	@Autowired PostprocessResponseValidator validator;
	@Autowired PostprocessResultStore resultStore;
	@Autowired NoticeAdoptionService adoption;
	@Autowired ApiCallRecorder apiCalls;
	/** 통과만 하는 spy: 기준 0건·미준비 시나리오가 평가 영역만 바꾼다({@link #criteriaArea}). 다른 시나리오는 실제 BE2 포트 값 그대로다. */
	@MockitoSpyBean
	NoticeFixedInputSource fixedInputs;
	@MockitoSpyBean
	a509.sai42.analysis.eligibility.StructuredEligibilityService structuredEligibility;

	E2eNoticeFixture notices;
	E2eCompanyFixture companies;

	@BeforeEach
	void setUp() {
		configureLedgerRoles();
		SERVERS.reset();
		notices = new E2eNoticeFixture(jdbc, tx, json, storage, transitions, recorder, parseStore, setStore, validator, resultStore, adoption);
		companies = new E2eCompanyFixture(jdbc, json, apiCalls);
		// 통과만 하는 spy: 운영 조립기가 만든 서버 판정을 분류 대역에 넘긴다(값은 바꾸지 않는다)
		doAnswer(invocation -> {
			@SuppressWarnings("unchecked")
			var approved = (Optional<NoticeExtractionApproval.Approved>) invocation.callRealMethod();
			approved.ifPresent(a -> SERVERS.judgments = a.judgments());
			return approved;
		}).when(approval).findApproved(any(), any());
		doAnswer(invocation -> {
			failures.add(invocation.getArgument(2));
			return invocation.callRealMethod();
		}).when(pipeline).failed(any(), any(), any());
	}

	/** 원장 역할(확정 이름, LOGIN)과 단계 한도·재큐잉 권한. 다른 시험의 작은 한도가 남아 있어도 매번 다시 연다. */
	void configureLedgerRoles() {
		for (String role : LEDGER_ROLES) {
			jdbc.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='" + role + "') THEN CREATE ROLE " + role
				+ " LOGIN PASSWORD '" + LEDGER_PASSWORD + "'; END IF; END $$");
		}
		jdbc.queryForList("""
			SELECT sp_configure_be3_llm_runtime_roles(?::name,?::name,?::name,
			    (SELECT jsonb_object_agg(stage,jsonb_build_object('requestMaxBytes',2097152,'responseMaxBytes',2097152))
			     FROM unnest(ARRAY['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING','TASK_MATCH']) AS stages(stage)))
			""", LEDGER_ROLES.get(0), LEDGER_ROLES.get(1), LEDGER_ROLES.get(2));
		jdbc.queryForList("SELECT sp_configure_be3_item_recovery_role(?::name)", LEDGER_ROLES.get(1));
	}

	// ---- 시나리오 ----

	@Test
	@DisplayName("정상: 대기열 항목이 3단계 평가·9.6을 거쳐 게시되고 8.1 카드와 8.2 상세에 점수·과업 범위가 보인다")
	void 정상_경로는_게시되고_추천_목록과_상세에_보인다() {
		var run = scenario(PERFORMANCE_CASE, new E2eCompanyFixture.Spec("SMALL", false));

		worker.poll();

		assertPublished(run);
		assertThat(FakeExternalServers.counts(SERVERS)).as("유료 호출은 단계마다 한 번, AI 9.6은 준비·후처리 한 번씩")
			.containsEntry("extraction", 1).containsEntry("classification", 1).containsEntry("scoring", 1)
			.containsEntry("taskMatchGms", 1).containsEntry("prepare", 1).containsEntry("finish", 1);
		assertThat(SERVERS.unexpected).isEmpty();
		Map<String, Object> row = analysisRow(run);
		assertThat(row).containsEntry("eligibility_summary", "SATISFIED");
		assertMatchesBe2AdoptionSample(run, "be2-v3-performance-sample.json");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM requirement_results WHERE analysis_id=? AND comparable", Long.class, row.get("id")))
			.as("핵심 과업 2개 모두 비교 결과").isEqualTo(2L);

		RecommendationCardResponse card = card(run).orElseThrow(() -> new AssertionError("8.1에 카드가 없다: " + state(run)));
		assertThat(card.score()).isNotNull();
		assertThat(card.score().official()).isNotNull();

		AnalysisDetailResult detail = analyses.detail(run.company().user(), run.company().company(), run.notice().opportunity());
		assertThat(detail.analysisId()).isEqualTo(row.get("id"));
		Map<String, Object> score = map(detail.recommendation().get("score"));
		assertThat(score).as("8.2 점수").isNotNull().containsKeys("official", "notEvaluableItemCount", "notEvaluablePoints");
		assertThat(score.get("official")).isEqualTo(card.score().official());
		assertThat(((Number) score.get("notEvaluableItemCount")).intValue()).isEqualTo(card.score().notEvaluableItemCount())
			.isEqualTo(notEvaluableCount(row.get("id")));
		Map<String, Object> coverage = map(detail.recommendation().get("taskFitCoverage"));
		assertThat(coverage).containsEntry("evidencedTaskCount", 2L).containsEntry("nonComparableTaskCount", 0L);
	}

	@Test
	@DisplayName("참가 제한: 공공 출처 중견기업이 소기업 조건에 걸리면 9.6을 부르지 않고 8.2에만 보인다")
	void 참가_제한은_9_6을_부르지_않고_상세에만_보인다() {
		// 공공 출처(금융위) 규모 값이라 회원 입력이 아니다 → COMPANY_SIZE_NOT_ELIGIBLE(참가 제한). 회원 입력이면 회사 정보 확인이 된다
		var run = scenario(SIZE_CASE, new E2eCompanyFixture.Spec("MIDDLE_STANDING", true));

		worker.poll();

		Map<String, Object> row = analysisRow(run);
		assertThat(row).as(state(run)).containsEntry("analysis_status", "SUCCEEDED").containsEntry("eligibility_summary", "PARTICIPATION_RESTRICTED");
		assertThat(FakeExternalServers.counts(SERVERS)).as("공식 채점·9.6 없음")
			.containsEntry("extraction", 1).containsEntry("classification", 1).containsEntry("scoring", 0)
			.containsEntry("taskMatchGms", 0).containsEntry("prepare", 0).containsEntry("finish", 0);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM requirement_results WHERE analysis_id=?", Long.class, row.get("id"))).isZero();
		assertThat(card(run)).as("8.1에는 없다").isEmpty();
		assertMatchesBe2AdoptionSample(run, "be2-v3-company-size-sample.json");
		AnalysisDetailResult detail = analyses.detail(run.company().user(), run.company().company(), run.notice().opportunity());
		assertThat(detail.analysisId()).isEqualTo(row.get("id"));
		assertThat(detail.recommendation()).containsEntry("eligibilityStatus", "PARTICIPATION_RESTRICTED");
	}

	@Test
	@DisplayName("비교 불가 포함: 9.6이 한 과업을 비교 불가로 돌려주면 103에 비교 불가로 남고 게시된다")
	void 비교_불가_과업은_103에_남고_게시된다() {
		var run = scenario(PERFORMANCE_CASE, new E2eCompanyFixture.Spec("SMALL", false));
		UUID ambiguous = run.notice().requirements().get("T-5");
		SERVERS.nonComparableTasks = Set.of(ambiguous);

		worker.poll();

		assertPublished(run);
		Map<String, Object> row = analysisRow(run);
		assertThat(jdbc.queryForMap("SELECT comparable, relevance_status, non_comparable_reason FROM requirement_results WHERE analysis_id=? AND requirement_id=?",
			row.get("id"), ambiguous)).containsEntry("comparable", false).containsEntry("non_comparable_reason", "NOTICE_TEXT_AMBIGUOUS")
			.containsEntry("relevance_status", null);
		AnalysisDetailResult detail = analyses.detail(run.company().user(), run.company().company(), run.notice().opportunity());
		Map<String, Object> coverage = map(detail.recommendation().get("taskFitCoverage"));
		assertThat(coverage).containsEntry("evidencedTaskCount", 1L).containsEntry("nonComparableTaskCount", 1L);
	}

	@Test
	@DisplayName("복구: 9.6 후처리가 5xx면 다시 대기열에 오르고, 재점유가 보관 응답으로 끝내 게시하며 GMS는 더 보내지 않는다")
	void 후처리_장애는_재대기열_뒤_보관_응답으로_끝나고_GMS를_다시_보내지_않는다() throws Exception {
		var run = scenario(PERFORMANCE_CASE, new E2eCompanyFixture.Spec("SMALL", false));
		SERVERS.finishFailures.set(1);

		worker.poll();

		Map<String, Object> item = item(run);
		assertThat(item).as(state(run)).containsEntry("item_status", "QUEUED").containsEntry("error_code", "TASK_MATCH_POSTPROCESS_PENDING");
		assertThat(analysisRow(run)).containsEntry("analysis_status", "RUNNING");
		assertThat(SERVERS.taskMatchGms.get()).isEqualTo(1);
		assertThat(SERVERS.finish.get()).isEqualTo(1);

		// 첫 송신의 원장 점유(30초)가 끝나야 검증을 재개할 수 있다. 재시도 간격(1분)은 소유자 SQL로 앞당긴다
		Thread.sleep(31_000);
		jdbc.update("UPDATE analysis_job_items SET next_retry_at=clock_timestamp()-interval '1 second' WHERE id=?", item.get("id"));
		worker.poll();

		assertPublished(run);
		assertThat(FakeExternalServers.counts(SERVERS)).as("GMS 유료 호출은 늘지 않고 AI 후처리만 한 번 더")
			.containsEntry("extraction", 1).containsEntry("classification", 1).containsEntry("scoring", 1)
			.containsEntry("taskMatchGms", 1).containsEntry("finish", 2);
		assertThat(card(run)).isPresent();
	}

	@Test
	@DisplayName("정성 추정(scoring-v6): 회사 근거가 있는 정성 항목도 범위(배점의 65~90%)와 함께 모델에 보내 범위 안 점수로 채점하고, 정량 항목 점수와 합쳐 게시한다")
	void 정성_항목도_범위_안에서_채점된다() {
		var run = scenario(PERFORMANCE_CASE, new E2eCompanyFixture.Spec("SMALL", false));
		UUID understanding = run.notice().criteria().get("V-2/I1"), method = run.notice().criteria().get("V-2/I2");

		worker.poll();

		assertPublished(run);
		Map<String, Object> row = analysisRow(run);
		assertThat(SERVERS.ratioRequests).as("추정을 쓰면 비율 경로를 고르지 않는다").isEmpty();
		assertThat(SERVERS.scoringRequests).hasSize(1);
		var sent = new java.util.HashMap<UUID, tools.jackson.databind.JsonNode>();
		SERVERS.scoringRequests.getFirst().path("officialItems").forEach(i -> sent.put(UUID.fromString(i.path("itemRef").asString()), i));
		// 사업 이해도(정성)는 범위와 함께, 수행 방법론(정량)은 범위 없이 보낸다
		assertThat(sent).containsKeys(understanding, method);
		var band = sent.get(understanding).path("estimateBand");
		assertThat(band.path("minimum").decimalValue()).isPositive();
		assertThat(sent.get(method).has("estimateBand")).isFalse();
		assertThat(reason(row.get("id"), understanding)).as("정성 항목이 평가 불가로 빠지지 않는다").isNotEqualTo("NOT_EVALUABLE");
		assertThat(reason(row.get("id"), method)).isNotEqualTo("NOT_EVALUABLE");
		AnalysisDetailResult detail = analyses.detail(run.company().user(), run.company().company(), run.notice().opportunity());
		Map<String, Object> score = map(detail.recommendation().get("score"));
		// 공식 점수 ≥ 정량(대역 3.5점) + 사업 이해도 범위 최저점(대역이 준 값)
		assertThat(new java.math.BigDecimal(score.get("official").toString()))
			.isGreaterThanOrEqualTo(new java.math.BigDecimal("3.5").add(band.path("minimum").decimalValue()));
		assertThat(((Number) score.get("notEvaluableItemCount")).intValue()).isEqualTo(notEvaluableCount(row.get("id")));
	}

	@Test
	@DisplayName("채점 대상 없음: 공식 항목이 모두 정성(가격은 보류)인데 정성 항목 중 평가 가능한 것이 없으면 채점 호출 없이 미평가 결과로 게시되고, 8.1·8.2에 점수 없이 보인다")
	void 채점_대상이_없으면_채점_호출_없이_미평가_결과로_게시된다() {
		var run = scenario(PERFORMANCE_CASE, new E2eCompanyFixture.Spec("SMALL", false));
		// AI 합의 11-12 5번·정성 비율 계약 v1: 정성 대상이 0개면 모델에 보낼 채점 대상이 없다. 점수를 만들어 우회하지 않고 명시적 미평가 결과로 닫는다.
		// 정성+가격 공고는 비율 분기이므로, 분류가 공식 항목을 모두 평가 불가로 대응하게 해 정성 대상을 0개로 만든다
		allOfficialQualitative();
		SERVERS.officialEvaluable = false;

		worker.poll();

		assertPublished(run);
		Map<String, Object> row = analysisRow(run);
		assertThat(row).containsEntry("eligibility_summary", "SATISFIED");
		assertThat(FakeExternalServers.counts(SERVERS)).as("공식 채점 호출 없음, 9.6은 그대로")
			.containsEntry("extraction", 1).containsEntry("classification", 1).containsEntry("scoring", 0)
			.containsEntry("taskMatchGms", 1).containsEntry("prepare", 1).containsEntry("finish", 1);
		assertThat(jdbc.queryForObject("SELECT model_output_json->>'result_kind' FROM company_opportunity_analyses WHERE id=?", String.class, row.get("id")))
			.isEqualTo("NOT_SCORED");
		assertThat(jdbc.queryForObject("SELECT recommendation_reason FROM company_opportunity_analyses WHERE id=?", String.class, row.get("id"))).isNull();
		// 11-14 fadd3fa6: 게시된 미평가 결과도 8.1에 점수 없이(점수 있는 카드 뒤에) 나온다
		assertThat(card(run)).as("미평가 결과는 8.1에 점수 없이 나온다").hasValueSatisfying(c -> {
			assertThat(c.score()).isNull(); assertThat(c.group()).isEqualTo("PRIORITY_REVIEW"); });
		AnalysisDetailResult detail = analyses.detail(run.company().user(), run.company().company(), run.notice().opportunity());
		assertThat(detail.analysisId()).isEqualTo(row.get("id"));
		assertThat(detail.recommendation()).containsKey("score");
		assertThat(detail.recommendation().get("score")).as("8.2 점수 없음").isNull();
		assertThat(notEvaluableCount(row.get("id"))).as("정성 항목은 평가 불가로 남는다").isGreaterThanOrEqualTo(1);
		assertThat(SERVERS.ratioRequests).isEmpty();
	}

	@Test
	@DisplayName("정성과 가격뿐인 공고(scoring-v6): 정성 비율 경로를 고르지 않고 정성 항목을 범위와 함께 보내 범위 안 점수로 게시하며 8.1·8.2 점수가 같다")
	void 정성과_가격뿐인_공고도_정성_추정으로_채점되어_게시된다() {
		var run = scenario(PERFORMANCE_CASE, new E2eCompanyFixture.Spec("SMALL", false));
		allOfficialQualitative();
		UUID understanding = run.notice().criteria().get("V-2/I1"), method = run.notice().criteria().get("V-2/I2");

		worker.poll();

		assertPublished(run);
		assertThat(FakeExternalServers.counts(SERVERS)).as("점수 채점 호출 한 번")
			.containsEntry("extraction", 1).containsEntry("classification", 1).containsEntry("scoring", 1)
			.containsEntry("taskMatchGms", 1).containsEntry("prepare", 1).containsEntry("finish", 1);
		assertThat(SERVERS.unexpected).isEmpty();
		assertThat(SERVERS.ratioRequests).as("v6 추정과 비율 경로는 섞지 않는다").isEmpty();
		assertThat(SERVERS.scoringRequests).hasSize(1);
		// 요청: 정성 항목만(가격 잎 없음), 항목마다 범위, 대역은 범위 최저점을 준다
		java.math.BigDecimal expected = java.math.BigDecimal.ZERO;
		java.util.Set<UUID> sent = new java.util.HashSet<>();
		for (var item : SERVERS.scoringRequests.getFirst().path("officialItems")) {
			sent.add(UUID.fromString(item.path("itemRef").asString()));
			assertThat(item.path("method").asString()).isEqualTo("QUALITATIVE");
			assertThat(item.has("estimateBand")).as("정성 항목은 범위와 함께 보낸다").isTrue();
			expected = expected.add(item.path("estimateBand").path("minimum").decimalValue());
		}
		assertThat(sent).contains(understanding, method);
		assertThat(expected).isPositive();

		Map<String, Object> row = analysisRow(run);
		assertThat(jdbc.queryForObject("SELECT model_output_json->>'result_kind' FROM company_opportunity_analyses WHERE id=?", String.class, row.get("id")))
			.isEqualTo("LLM_ASSESSMENT");
		assertThat(reason(row.get("id"), understanding)).isNotEqualTo("NOT_EVALUABLE");
		assertThat(reason(row.get("id"), method)).isNotEqualTo("NOT_EVALUABLE");

		RecommendationCardResponse card = card(run).orElseThrow(() -> new AssertionError("8.1에 카드가 없다: " + state(run)));
		// 보낸 정성 항목 최저점 합 이상(보내지 않은 정성 항목은 서버 최저점이 더해진다)
		assertThat(new java.math.BigDecimal(card.score().official().toString())).as("8.1 점수").isGreaterThanOrEqualTo(expected);
		AnalysisDetailResult detail = analyses.detail(run.company().user(), run.company().company(), run.notice().opportunity());
		Map<String, Object> score = map(detail.recommendation().get("score"));
		assertThat(new java.math.BigDecimal(score.get("official").toString())).as("8.2 점수 = 8.1 점수")
			.isEqualByComparingTo(new java.math.BigDecimal(card.score().official().toString()));
		assertThat(((Number) score.get("notEvaluableItemCount")).intValue()).isEqualTo(card.score().notEvaluableItemCount())
			.isEqualTo(notEvaluableCount(row.get("id")));
	}

	// ---- 도우미 ----

	/** 추출 대역이 정량 공식 항목을 정성으로 낸다(가격 잎은 BE2 묶음 종류로 PRICE 그대로). 공식 잎이 정성과 가격뿐인 공고가 된다. */
	@Test
	@DisplayName("기준 0건(AI 합의 11-13): 평가 영역이 증명된 빈 영역이면 추출·분류·채점 호출 없이 9.6만 거쳐 미평가 결과로 게시되고, 충족 자격 조건의 근거는 서버 판정이 센 실적 근거다")
	void 채점_기준이_없는_공고는_유료_호출_없이_미평가_결과로_게시된다() {
		var run = scenario(PERFORMANCE_CASE, new E2eCompanyFixture.Spec("SMALL", false));
		criteriaArea(run, new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED, reviewSnapshot(run)));

		worker.poll();

		assertPublished(run);
		assertThat(FakeExternalServers.counts(SERVERS)).as("추출·분류·채점 없음, 9.6만")
			.containsEntry("extraction", 0).containsEntry("classification", 0).containsEntry("scoring", 0)
			.containsEntry("taskMatchGms", 1).containsEntry("prepare", 1).containsEntry("finish", 1);
		assertThat(SERVERS.unexpected).isEmpty();
		Map<String, Object> row = analysisRow(run);
		assertThat(row).containsEntry("eligibility_summary", "SATISFIED");
		assertThat(jdbc.queryForObject("SELECT model_output_json->>'result_kind' FROM company_opportunity_analyses WHERE id=?", String.class, row.get("id")))
			.isEqualTo("NOT_SCORED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM evaluation_preparation_results WHERE analysis_id=?", Long.class, row.get("id"))).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_llm_ledger WHERE analysis_id=? AND kind='CALL' AND stage IN ('EXTRACTION','CLASSIFICATION','SCORING')",
			Long.class, row.get("id"))).as("유료 3단계 CALL 없음").isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_llm_ledger WHERE analysis_id=? AND kind='PLAN'", Long.class, row.get("id"))).isEqualTo(1L);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM eligibility_results r JOIN analysis_evidence_links e ON e.eligibility_result_id=r.id AND e.evidence_role='SUPPORTING'
			WHERE r.analysis_id=? AND r.judgment_status='SATISFIED' AND NOT r.is_not_applicable""", Long.class, row.get("id")))
			.as("충족 조건의 회사 근거 연결(서버 판정이 센 실적 근거)").isPositive();
		assertThat(card(run)).as("미평가 결과는 8.1에 점수 없이 나온다(11-14 fadd3fa6)").hasValueSatisfying(c -> {
			assertThat(c.score()).isNull(); assertThat(c.group()).isEqualTo("PRIORITY_REVIEW"); });
		AnalysisDetailResult detail = analyses.detail(run.company().user(), run.company().company(), run.notice().opportunity());
		assertThat(detail.analysisId()).isEqualTo(row.get("id"));
		assertThat(detail.recommendation()).containsKey("score");
		assertThat(detail.recommendation().get("score")).as("8.2 점수 없음").isNull();
	}

	@Test
	@DisplayName("기준 미준비: 평가 영역이 NOT_READY(배점 미해석·미채택·증명 없음)이면 지금처럼 유료 호출 전에 보류한다")
	void 평가_영역이_미준비면_호출_없이_보류한다() {
		var run = scenario(PERFORMANCE_CASE, new E2eCompanyFixture.Spec("SMALL", false));
		criteriaArea(run, new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.NOT_READY, null));

		worker.poll();

		assertThat(FakeExternalServers.counts(SERVERS).values()).as("아무 호출도 없다").containsOnly(0);
		var item = item(run);
		assertThat(item).as(state(run)).containsEntry("error_code", "PLAN_NOT_READY");
		assertThat((String) item.get("error_message")).contains("NOT_READY");
		assertThat(jdbc.queryForList("SELECT id FROM company_opportunity_analyses WHERE analysis_job_item_id=? AND analysis_status='SUCCEEDED'", run.item())).isEmpty();
	}

	@Test
	@DisplayName("증명된 기준 0건은 비교 정보가 없어도 원문 확인 필요·점수 null을 보존해 상세에 게시한다")
	void 빈_평가의_원문확인_필요를_미평가_상세에_보존한다() {
		var run = scenario(PERFORMANCE_CASE, new E2eCompanyFixture.Spec("SMALL", false));
		criteriaArea(run, new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED, reviewSnapshot(run)), true);

		worker.poll();

		assertPublished(run);
		assertThat(FakeExternalServers.counts(SERVERS)).containsEntry("extraction", 0).containsEntry("classification", 0)
			.containsEntry("scoring", 0).containsEntry("taskMatchGms", 1).containsEntry("prepare", 1).containsEntry("finish", 1);
		assertThat(SERVERS.unexpected).isEmpty();
		var row = analysisRow(run);
		assertThat(row).containsEntry("eligibility_summary", "SOURCE_REVIEW_REQUIRED");
		assertThat(jdbc.queryForObject("SELECT model_output_json->>'result_kind' FROM company_opportunity_analyses WHERE id=?", String.class, row.get("id")))
			.isEqualTo("NOT_SCORED");
		assertThat(jdbc.queryForObject("SELECT result_summary_json#>>'{flags,needs_source_review}' FROM company_opportunity_analyses WHERE id=?", String.class, row.get("id")))
			.isEqualTo("true");
		// 11-15: 비교 정보가 없는 잎은 자격 합성에서 빠져 해당 없음으로 저장된다. 판정할 조건이 0개라 요약은 지금처럼 원문 확인 필요다
		assertThat(appliedLeaves(row.get("id"))).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_llm_ledger WHERE analysis_id=? AND kind='CALL' AND stage IN ('EXTRACTION','CLASSIFICATION','SCORING')", Long.class, row.get("id"))).isZero();
		assertThat(card(run)).as("원문 확인 필요 미평가 결과도 8.1에 점수 없이 나온다(11-14 fadd3fa6)").hasValueSatisfying(c -> {
			assertThat(c.score()).isNull(); assertThat(c.group()).isEqualTo("CHECK_BEFORE_REVIEW"); assertThat(c.needsSourceReview()).isTrue(); });
		var detail = analyses.detail(run.company().user(), run.company().company(), run.notice().opportunity());
		assertThat(detail.analysisId()).isEqualTo(row.get("id"));
		assertThat(detail.currentValidity()).isEqualTo("CURRENT");
		assertThat(detail.recommendation()).containsEntry("score", null).containsEntry("eligibilityStatus", "SOURCE_REVIEW_REQUIRED");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_opportunity_analyses a,
			LATERAL jsonb_array_elements(a.fixed_input_json#>'{envelope,eligibilityRules}') r
			WHERE a.id=? AND r->>'kind'='CONDITION' AND jsonb_array_length(r->'noticeEvidenceIds')>0
			""", Long.class, row.get("id"))).as("원문 근거 ID는 고정 입력에서 보존된다").isPositive();
		// 이 시험은 고정 입력에서만 비교 정보를 지우고 010 행(predicate_json)은 그대로라 상세는 해당 없음으로 보인다.
		// 운영은 고정 입력과 010이 같은 값이라 원문 참고(referenceOnly)로 보인다(AnalysisQueryRepositoryTest·AnalysisQueryServiceTest)
		assertThat(detail.eligibilityConditions()).isNotEmpty().allSatisfy(condition -> {
			assertThat(condition.notApplicable()).isTrue();
			assertThat(condition.status()).isNull();
			assertThat(condition.requirement()).isNotBlank();
			// 기존 BE2 AnalysisNoticeAdapter는 근거 열람 확인을 아직 제공하지 않는다. 인용을 만들어 노출하지 않는다.
			assertThat(condition.noticeEvidence()).isNull();
			assertThat(condition.companyEvidence()).isEmpty();
		});
	}


	@Test
	@DisplayName("010 원문확인 계획 + 112 참가제한: 빈 기준을 점수 없이 상세 게시하고 9.6은 호출하지 않는다")
	void emptySourceReviewWithStructuredExclusionPublishesWithoutPaidCalls() {
		var run = scenario(PERFORMANCE_CASE, new E2eCompanyFixture.Spec("SMALL", false));
		criteriaArea(run, new NoticeFixedInputSource.Area(NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED, reviewSnapshot(run)), true);
		// 010 비교 정보 없음과 독립적인 나라장터 112 정형 제한의 EXCLUDED 조합을 재현한다.
		doAnswer(invocation -> {
			var real=(a509.sai42.analysis.eligibility.StructuredEligibilityService.Result)invocation.callRealMethod();
			return new a509.sai42.analysis.eligibility.StructuredEligibilityService.Result(
				new a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Judgment(
					a509.sai42.analysis.eligibility.JudgmentStatus.PARTICIPATION_RESTRICTED,"INDUSTRY_NOT_ALLOWED",
					a509.sai42.analysis.eligibility.StructuredEligibilityJudge.Basis.PUBLIC),
				real.region(),real.sanction(),real.provenance(),real.inputs());
		}).when(structuredEligibility).assess(org.mockito.ArgumentMatchers.eq(run.notice().unitRevision()),any(),any());
		worker.poll();
		assertPublished(run);
		var row = analysisRow(run);
		assertThat(row).containsEntry("eligibility_summary", "PARTICIPATION_RESTRICTED");
		assertThat(jdbc.queryForObject("SELECT model_output_json->>'result_kind' FROM company_opportunity_analyses WHERE id=?", String.class, row.get("id"))).isEqualTo("NOT_SCORED");
		assertThat(appliedLeaves(row.get("id"))).as("비교 정보 없는 잎은 해당 없음(11-15)").isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_filter_results WHERE analysis_id=? AND application_status='EXCLUDED'", Long.class, row.get("id"))).isPositive();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_llm_ledger WHERE analysis_id=? AND kind='CALL'", Long.class, row.get("id"))).isZero();
		assertThat(FakeExternalServers.counts(SERVERS)).containsEntry("extraction", 0).containsEntry("classification", 0).containsEntry("scoring", 0).containsEntry("taskMatchGms", 0).containsEntry("prepare", 0).containsEntry("finish", 0);
		assertThat(card(run)).isEmpty();
		var detail=analyses.detail(run.company().user(),run.company().company(),run.notice().opportunity());
		assertThat(detail.currentValidity()).isEqualTo("CURRENT");
		assertThat(detail.recommendation()).containsEntry("score", null).containsEntry("eligibilityStatus", "PARTICIPATION_RESTRICTED");
		// 고정 입력만 비교 정보를 지운 시험이라 010 행 기준 상세는 해당 없음이다(위 시험 설명과 같음)
		assertThat(detail.eligibilityConditions()).allSatisfy(c -> assertThat(c.notApplicable()).isTrue());
	}

	/** 자격 판정에 들어간(해당 없음이 아닌) 잎 조건 수. */
	long appliedLeaves(Object analysisId) {
		return jdbc.queryForObject("""
			SELECT count(*) FROM eligibility_results e JOIN eligibility_rule r ON r.id=e.eligibility_rule_id
			WHERE e.analysis_id=? AND r.rule_kind='CONDITION' AND NOT e.is_not_applicable""", Long.class, analysisId);
	}

	/** BE2 고정 입력 포트를 감싸 이 공고의 평가 영역만 바꾼다(기준 0건·미준비 시나리오). 그 밖의 값은 실제 포트 값 그대로다. */
	void criteriaArea(Run run, NoticeFixedInputSource.Area area) {
		criteriaArea(run, area, false);
	}

	/** 비교 정보가 없는 운영 입력을 재현한다. 원래 조건·근거·논리 구조는 보존한다. */
	void criteriaArea(Run run, NoticeFixedInputSource.Area area, boolean missingComparison) {
		org.mockito.stubbing.Answer<Object> rewrite = invocation -> {
			@SuppressWarnings("unchecked")
			var real = (Optional<NoticeFixedInputSource.FixedInput>) invocation.callRealMethod();
			return real.map(f -> !run.notice().unitRevision().equals(f.noticeVersionId()) ? f
				: new NoticeFixedInputSource.FixedInput(f.noticeVersionId(), f.revisionNo(), f.bundleId(), f.pointerSeq(), f.contentHash(),
					f.eligibilityArea(), missingComparison ? f.eligibilityRules().stream().map(r -> new NoticeFixedInputSource.EligibilityRule(
						r.ruleId(), r.parentRuleId(), r.kind(), r.logicalOperator(), r.mandatory(), r.requirement(), r.applicationScope(),
						null, null, r.resultSchemaVersion(), r.processorVersion(), r.evidenceSpanIds())).toList() : f.eligibilityRules(),
					area, List.of(), List.of(), f.tasksArea(), f.tasks(), f.weights(), f.ruleVersions(), f.dates()));
		};
		doAnswer(rewrite).when(fixedInputs).fixedInput(any());
		doAnswer(rewrite).when(fixedInputs).fixedInput(any(), any(), anyLong());
	}

	/** 채택 묶음의 검토 스냅숏(S2) — EMPTY_CONFIRMED 영역의 증명 참조. */
	UUID reviewSnapshot(Run run) {
		return jdbc.queryForObject("SELECT review_snapshot_id FROM notice_adoption_bundle WHERE id=?", UUID.class, run.notice().bundle());
	}

	void allOfficialQualitative() {
		var base = SERVERS.extractionAnswer;
		SERVERS.extractionAnswer = () -> {
			var answer = base.get();
			for (var criterion : answer.path("officialCriteria"))
				if (criterion instanceof tools.jackson.databind.node.ObjectNode node && "QUANTITATIVE".equals(node.path("evaluationType").asString()))
					node.put("evaluationType", "QUALITATIVE");
			return answer;
		};
	}

	record Run(E2eNoticeFixture.Notice notice, E2eCompanyFixture.Company company, UUID job, UUID item) {
	}

	/** 공고·기업·접수(138) 대기열 항목 하나. 추출 대역은 이 공고 문서로 답한다. */
	Run scenario(String caseName, E2eCompanyFixture.Spec spec) {
		var notice = notices.create("종단 시험 합성 데이터 플랫폼 구축 " + UUID.randomUUID().toString().substring(0, 8), "TEST_AI", caseName);
		var company = companies.create(spec, TEST_AI_FIELD);
		var answer = notices.extractionAnswer(notice);
		SERVERS.extractionAnswer = answer::deepCopy;
		UUID job = UUID.randomUUID(), item = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO analysis_jobs(id,company_id,data_basis,trigger_type,application_context_json,application_context_hash,rules_version,requested_at)
			VALUES(?,?,'COMPANY_SHARED','ON_DEMAND_REQUESTED',fn_be3_normalize_application_context(?::jsonb),
			    fn_be3_application_context_hash(?::jsonb),'task-fit-v1',now())
			""", job, company.company(), CONTEXT, CONTEXT);
		jdbc.update("""
			INSERT INTO analysis_job_items(id,analysis_job_id,company_id,opportunity_id,data_basis,request_sequence)
			VALUES(?,?,?,?,'COMPANY_SHARED',1)""", item, job, company.company(), notice.opportunity());
		return new Run(notice, company, job, item);
	}

	void assertPublished(Run run) {
		Map<String, Object> row = analysisRow(run);
		assertThat(row).as(state(run)).containsEntry("analysis_status", "SUCCEEDED").containsEntry("publication_outcome", "PUBLISHED");
		assertThat(item(run)).containsEntry("item_status", "SUCCEEDED");
		assertThat(jdbc.queryForObject("SELECT publication_status FROM current_recommendations WHERE analysis_id=?", String.class, row.get("id")))
			.isEqualTo("VISIBLE");
	}

	Map<String, Object> analysisRow(Run run) {
		var rows = jdbc.queryForList("""
			SELECT id, analysis_status, publication_outcome, eligibility_summary, task_fit_summary, recommendation_group
			FROM company_opportunity_analyses WHERE analysis_job_item_id=?""", run.item());
		assertThat(rows).as(state(run)).hasSize(1);
		return rows.getFirst();
	}

	Map<String, Object> item(Run run) {
		return jdbc.queryForMap("SELECT id, item_status, error_code, error_message, attempt_count FROM analysis_job_items WHERE id=?", run.item());
	}

	Optional<RecommendationCardResponse> card(Run run) {
		return recommendations.get(run.company().user(), run.company().company(), new RecommendationFilters(null, null, null), null, 20)
			.items().stream().filter(c -> c.noticeId().equals(run.notice().opportunity())).findFirst();
	}

	String reason(Object analysis, UUID criterion) {
		return jdbc.queryForObject("SELECT reason_text FROM evaluation_preparation_results WHERE analysis_id=? AND evaluation_criterion_id=?",
			String.class, analysis, criterion);
	}

	int notEvaluableCount(Object analysis) {
		return jdbc.queryForObject("SELECT count(*) FROM evaluation_preparation_results WHERE analysis_id=? AND reason_text='NOT_EVALUABLE'",
			Integer.class, analysis);
	}

	/**
	 * BE2 v3 채택 표본(BE2 PostprocessV3SampleStoreTest가 실제 DB로 만든 포트 값, {@code contracts/be3-e2e/be2-v3-*-sample.json}, BE2 해당 구현의 contracts/be2-adoption-manifest/ 4·6번과 같은 내용)과
	 * 이 시험 공고의 BE2 포트 값이 같은 모양인지: 자격 조건(비교 칸·요구값·R 형식), 평가 항목(이름·묶음·배점·잎), 과업 근거 상태, 날짜 칸.
	 * 과업 수만 다르다(표본 3개, 이 시험 2개 — 병합 이유는 {@link E2eNoticeFixture}).
	 */
	void assertMatchesBe2AdoptionSample(Run run, String sampleName) {
		var sample = json.readTree(readResource("/contracts/be3-e2e/" + sampleName)).path("be3Port");
		tools.jackson.databind.JsonNode port = json.valueToTree(fixedInputs.fixedInput(run.notice().unitRevision()).orElseThrow());
		assertThat(port.path("noticeVersionId").asString()).isEqualTo(run.notice().unitRevision().toString());
		for (String field : List.of("kind", "logicalOperator", "mandatory", "requirement", "applicationScope", "comparison", "requiredValue", "resultSchemaVersion")) {
			assertThat(port.path("eligibilityRules").path(0).path(field)).as("자격 조건 " + field).isEqualTo(sample.path("eligibilityRules").path(0).path(field));
		}
		assertThat(port.path("eligibilityRules").size()).isEqualTo(sample.path("eligibilityRules").size());
		assertThat(port.path("eligibilityRules").path(0).path("evidenceSpanIds").size()).isEqualTo(1);
		assertThat(criteriaShape(port)).as("평가 항목").isEqualTo(criteriaShape(sample));
		assertThat(port.path("tasksArea").path("taskEvidenceState")).isEqualTo(sample.path("tasksArea").path("taskEvidenceState"));
		port.path("tasks").forEach(task -> assertThat(task.path("evidenceSpanIds").isEmpty()).isFalse());
		assertThat(port.path("dates").path("registrationDeadlineAt").isNull()).isTrue();
		assertThat(port.path("dates").path("bidDeadlineAt").isString()).isTrue();
	}

	static java.util.Set<String> criteriaShape(tools.jackson.databind.JsonNode input) {
		java.util.Set<String> shape = new java.util.TreeSet<>();
		input.path("criteria").forEach(c -> shape.add(c.path("title").asString() + "|" + c.path("evaluationStage").asString() + "|"
			+ c.path("officialPoints").decimalValue().stripTrailingZeros().toPlainString() + "|" + c.path("leaf").asBoolean()));
		return shape;
	}

	static byte[] readResource(String path) {
		try (var in = OperationalPipelineEndToEndTest.class.getResourceAsStream(path)) {
			return in.readAllBytes();
		} catch (java.io.IOException e) {
			throw new IllegalStateException(e);
		}
	}

	@SuppressWarnings("unchecked")
	static Map<String, Object> map(Object value) {
		return (Map<String, Object>) value;
	}

	/** 실패 진단: 항목·분석 상태와 대역 호출 횟수(원문·SQL 메시지는 항목 오류 칸에 남은 사유 코드만). */
	String state(Run run) {
		return "item=" + jdbc.queryForList("SELECT item_status, error_code, error_message, attempt_count FROM analysis_job_items WHERE id=?", run.item())
			+ " job=" + jdbc.queryForList("SELECT job_status FROM analysis_jobs WHERE id=?", run.job())
			+ " analyses=" + jdbc.queryForList("SELECT analysis_status, publication_outcome, eligibility_summary FROM company_opportunity_analyses WHERE analysis_job_item_id=?", run.item())
			+ " calls=" + FakeExternalServers.counts(SERVERS) + " unexpected=" + SERVERS.unexpected + " causes=" + causes();
	}

	String causes() {
		List<String> causes = new java.util.ArrayList<>();
		for (Throwable failure : failures) {
			StringBuilder chain = new StringBuilder();
			for (Throwable t = failure; t != null; t = t.getCause()) chain.append(t.getClass().getSimpleName()).append(": ").append(t.getMessage()).append(" <- ");
			StackTraceElement[] trace = failure.getStackTrace();
			for (int i = 0; i < Math.min(8, trace.length); i++) chain.append(" | at ").append(trace[i]);
			causes.add(chain.toString());
		}
		return causes.toString();
	}
}
