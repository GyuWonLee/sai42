package a509.sai42.analysis.migration;

import static a509.sai42.analysis.migration.Be3FinalizeAnalysisMigrationTest.JSON;
import static a509.sai42.analysis.migration.Be3FinalizeAnalysisMigrationTest.evidenceManifestParent;
import static a509.sai42.analysis.migration.Be3FinalizeAnalysisMigrationTest.manifestFile;
import static a509.sai42.analysis.migration.Be3FinalizeAnalysisMigrationTest.replayManifest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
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

import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.migration.Be3FinalizeAnalysisMigrationTest.TaskMode;
import a509.sai42.analysis.result.AnalysisFinalizationRepository;
import a509.sai42.analysis.result.AnalysisResultPersistence;
import a509.sai42.analysis.result.AnalysisResultRepository;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository;
import a509.sai42.company.api.MembershipQueryService;

/**
 * 앱 런타임 로그인 역할로 결과 저장·최종화. 101 결과 문서 조립을 SECURITY DEFINER 함수
 * {@code fn_be3_adopted_output}으로 옮긴 뒤, 소유자가 아닌 앱 역할이 실제로 끝까지 저장·게시할 수 있는지 PG16에서 본다.
 * <ul>
 *   <li>역할: 비소유자·비슈퍼유저·스키마 CREATE 없음인 LOGIN 역할. 운영 순서 그대로 Flyway → 실제 {@code infra/prod/after-migration-grants.sql}
 *       (운영 역할 이름 sai42_app만 이 역할로, DB·이관 역할 확인 조건만 끔) → 활성화 설정기 {@code sp_configure_be3_runtime_role}.</li>
 *   <li>앱 쪽(결과 저장 {@link AnalysisResultPersistence}·{@link AnalysisResultRepository}, 최종화 {@link AnalysisFinalizationRepository})은
 *       그 역할의 자격 증명으로 연 별도 연결에서만 돈다({@code SET ROLE} 아님, session_user도 앱 역할).</li>
 *   <li>원장 쓰기(분류·채점 호출, 계획 등록)와 공고·회사 픽스처는 운영처럼 원장 역할·소유자 연결에 둔다.</li>
 * </ul>
 * 픽스처는 {@link Be3FinalizeAnalysisMigrationTest}의 저장 직전 도우미를 이 클래스의 컨테이너로 돌려 쓴다.
 */
@Testcontainers
class Be3AppRuntimeRoleResultSaveTest {
	@Container static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");
	static final String APP = "be3_app_login";
	/** 시험 컨테이너 전용 값(운영 자격 증명 아님). */
	static final String APP_PASSWORD = "be3-app-login-test-only";

	static JdbcTemplate app;
	static TransactionTemplate appTx;
	static AnalysisResultPersistence persistence;
	static MembershipQueryService memberships;

	@BeforeAll static void migrate() throws Exception {
		Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
			.locations("classpath:db/migration").load().migrate();
		var owner = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
		// 최종화 시험의 픽스처 도우미가 쓰는 정적 연결을 이 컨테이너로 돌린다(시험 클래스는 차례로 실행된다).
		// 표본 부모 공고 캐시는 다른 컨테이너 값이므로 비운다.
		Be3FinalizeAnalysisMigrationTest.jdbc = new JdbcTemplate(owner);
		Be3FinalizeAnalysisMigrationTest.tx = new TransactionTemplate(new JdbcTransactionManager(owner));
		Be3FinalizeAnalysisMigrationTest.claims = new AnalysisItemClaimRepository(new NamedParameterJdbcTemplate(owner));
		Be3FinalizeAnalysisMigrationTest.evidenceParent = null;
		Be3FinalizeAnalysisMigrationTest.appRuntimeRoleName = null;

		// 운영 순서: 공통 grants(배포마다) → BE3 활성화 설정기(운영자 절차)
		var ownerJdbc = Be3FinalizeAnalysisMigrationTest.jdbc;
		ownerJdbc.execute("CREATE ROLE " + APP + " LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS PASSWORD '" + APP_PASSWORD + "'");
		String grants = Files.readString(infra("after-migration-grants.sql"), StandardCharsets.UTF_8)
			.replace("current_user <> 'sai42_migrator' OR current_database() <> 'sai42'", "false")
			.replace("sai42_app", APP);
		Be3FinalizeAnalysisMigrationTest.tx.executeWithoutResult(s -> ownerJdbc.execute(grants));
		ownerJdbc.queryForList("SELECT sp_configure_be3_runtime_role('" + APP + "')");

		var appData = new DriverManagerDataSource(DB.getJdbcUrl(), APP, APP_PASSWORD);
		app = new JdbcTemplate(appData);
		appTx = new TransactionTemplate(new JdbcTransactionManager(appData));
		var named = new NamedParameterJdbcTemplate(appData);
		persistence = new AnalysisResultPersistence(new AnalysisResultRepository(named), named);
		memberships = org.mockito.Mockito.mock(MembershipQueryService.class);
	}

	@AfterAll static void forgetContainer() {
		Be3FinalizeAnalysisMigrationTest.evidenceParent = null;
		Be3FinalizeAnalysisMigrationTest.appRuntimeRoleName = null;
	}

	static Path infra(String name) {
		for (Path candidate : List.of(Path.of("../../infra/prod/" + name), Path.of("infra/prod/" + name)))
			if (Files.exists(candidate)) return candidate;
		throw new IllegalStateException(name + " not found");
	}

	/** 앱 연결로 저장한 뒤 별도 TX에서 운영 최종화 저장소(앱 연결)로 게시한다. */
	static AnalysisFinalizationRepository.Outcome saveAndFinalizeAsApp(UUID analysis, java.util.function.Consumer<AnalysisResultPersistence> save) {
		appTx.executeWithoutResult(s -> save.accept(persistence));
		UUID company = owner().queryForObject("""
			SELECT p.company_id FROM company_opportunity_analyses a JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
			WHERE a.id=?""", UUID.class, analysis);
		org.mockito.Mockito.when(memberships.findAnalysisTargetCompanyIds(org.mockito.ArgumentMatchers.any())).thenReturn(List.of(company));
		var finalizer = new AnalysisFinalizationRepository(app, memberships);
		return appTx.execute(s -> finalizer.finalizeAnalysis(analysis, UUID.randomUUID(), UUID.randomUUID(), "analysis:" + analysis + ":1"));
	}

	static JdbcTemplate owner() { return Be3FinalizeAnalysisMigrationTest.jdbc; }

	static Map<String, Object> published(UUID analysis) {
		return owner().queryForMap("""
			SELECT a.analysis_status::text AS status, a.publication_outcome::text AS outcome, a.model_output_json->>'result_kind' AS kind,
			    a.adopted_plan_id::text AS adopted, a.model_output_json->>'planRowId' AS plan_row, a.recommendation_reason AS reason,
			    (SELECT count(*) FROM current_recommendations r WHERE r.analysis_id=a.id) AS recommendations,
			    (SELECT count(*) FROM analysis_llm_ledger l WHERE l.analysis_id=a.id AND l.kind='CALL' AND l.stage='SCORING') AS scoring
			FROM company_opportunity_analyses a WHERE a.id=?""", analysis);
	}

	@Test void 앱_연결은_설정기를_적용한_비소유자_로그인_역할이고_원장_표를_직접_읽지_못한다() {
		assertThat(app.queryForMap("SELECT current_user::text AS cur, session_user::text AS ses"))
			.containsEntry("cur", APP).containsEntry("ses", APP);
		String tableOwner = owner().queryForObject("SELECT pg_get_userbyid(relowner)::text FROM pg_class WHERE oid='company_opportunity_analyses'::regclass",
			String.class);
		assertThat(owner().queryForMap("""
			SELECT r.rolsuper AS super, r.rolcreaterole AS createrole, r.rolcreatedb AS createdb, r.rolbypassrls AS bypassrls,
			    has_schema_privilege(r.rolname,'public','CREATE') AS can_create, pg_has_role(r.rolname,?,'MEMBER') AS owner_member
			FROM pg_roles r WHERE r.rolname=?""", tableOwner, APP))
			.containsEntry("super", false).containsEntry("createrole", false).containsEntry("createdb", false)
			.containsEntry("bypassrls", false).containsEntry("can_create", false).containsEntry("owner_member", false);

		assertThatThrownBy(() -> app.queryForList("SELECT 1 FROM analysis_llm_ledger LIMIT 1"))
			.satisfies(e -> assertThat(sqlState(e)).isEqualTo("42501")).rootCause()
			.hasMessageContaining("permission denied for table analysis_llm_ledger");
		assertThatThrownBy(() -> app.update("INSERT INTO current_recommendations(id) VALUES(gen_random_uuid())"))
			.as("게시 표는 최종화 함수로만 쓴다").satisfies(e -> assertThat(sqlState(e)).isEqualTo("42501"));
	}

	@Test void 채점_결과는_앱_로그인_역할로_저장되고_최종화되어_게시된다() throws Exception {
		var draft = Be3FinalizeAnalysisMigrationTest.scoredInputs(true);

		var outcome = saveAndFinalizeAsApp(draft.analysis(), draft::persistWith);

		assertThat(outcome).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
		assertThat(published(draft.analysis())).containsEntry("status", "SUCCEEDED").containsEntry("outcome", "PUBLISHED")
			.containsEntry("kind", "LLM_ASSESSMENT").containsEntry("adopted", draft.planRow().toString())
			.containsEntry("recommendations", 1L).containsEntry("scoring", 1L);
		assertThat(owner().queryForMap("""
			SELECT r.preparation_status::text AS status, (SELECT count(*) FROM analysis_evidence_links l WHERE l.evaluation_preparation_result_id=r.id
			    AND l.company_profile_revision_evidence_id=?) AS links
			FROM evaluation_preparation_results r WHERE r.analysis_id=? AND r.evaluation_criterion_id=?""",
			draft.profileEvidence(), draft.analysis(), draft.criterion()))
			.as("110 READY와 105 근거 연결도 앱 역할로 저장됐다").containsEntry("status", "READY").containsEntry("links", 1L);
		assertThat(owner().queryForObject("SELECT count(*) FROM eligibility_results WHERE analysis_id=?", Long.class, draft.analysis()))
			.as("102 조건별 판정").isPositive();
		assertThat(owner().queryForObject("SELECT count(*) FROM requirement_results WHERE analysis_id=?", Long.class, draft.analysis()))
			.as("103 과업 결과").isPositive();
	}

	@Test void 자격_전용_결과는_앱_로그인_역할로_저장되고_최종화되어_게시된다() throws Exception {
		var file = replayManifest(manifestFile("3_ready_with_evidence.json"));
		var port = JSON.treeToValue(file.get("be3Port"), NoticeFixedInputSource.FixedInput.class);
		UUID parent = evidenceManifestParent(file);
		var inputs = Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(parent, port, "COMPANY_INFO_REQUIRED", TaskMode.NORMAL);

		var outcome = saveAndFinalizeAsApp(inputs.analysis(), inputs::persistWith);

		assertThat(outcome).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
		var row = published(inputs.analysis());
		assertThat(row).containsEntry("status", "SUCCEEDED").containsEntry("outcome", "PUBLISHED").containsEntry("kind", "ELIGIBILITY_ONLY")
			.containsEntry("recommendations", 1L).containsEntry("scoring", 0L).containsEntry("reason", null);
		assertThat(row.get("adopted")).isNotNull().isEqualTo(row.get("plan_row"));
		assertThat(owner().queryForMap("""
			SELECT (SELECT count(*) FROM eligibility_results e WHERE e.analysis_id=?) AS rules,
			    (SELECT count(*) FROM evaluation_preparation_results e WHERE e.analysis_id=? AND e.preparation_status::text='NOT_EVALUATED') AS criteria,
			    (SELECT count(*) FROM requirement_results r WHERE r.analysis_id=?) AS tasks""",
			inputs.analysis(), inputs.analysis(), inputs.analysis()))
			.containsEntry("rules", (long) port.eligibilityRules().size()).containsEntry("criteria", (long) port.criteria().size())
			.containsEntry("tasks", (long) port.tasks().size());
		assertThat(owner().queryForList("SELECT DISTINCT not_evaluated_reason FROM evaluation_preparation_results WHERE analysis_id=?",String.class,inputs.analysis()))
            .containsExactly("ELIGIBILITY_NOT_SATISFIED");
	}

	@Test void 채택입력_원문확인_결과는_미확인을_보존하고_확인후검토로_게시한다() throws Exception {
		var file=replayManifest(manifestFile("3_ready_with_evidence.json"));var port=JSON.treeToValue(file.get("be3Port"),NoticeFixedInputSource.FixedInput.class);
		var inputs=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(evidenceManifestParent(file),port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true);
		assertThat(saveAndFinalizeAsApp(inputs.analysis(),inputs::persistWith)).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
		assertThat(published(inputs.analysis())).containsEntry("status","SUCCEEDED").containsEntry("kind","ELIGIBILITY_ONLY").containsEntry("scoring",0L).containsEntry("recommendations",1L);
		assertThat(owner().queryForMap("SELECT eligibility_summary::text eligibility,recommendation_group::text grp,result_summary_json#>>'{flags,needs_source_review}' review FROM company_opportunity_analyses WHERE id=?",inputs.analysis()))
			.containsEntry("eligibility","SOURCE_REVIEW_REQUIRED").containsEntry("grp","CHECK_BEFORE_REVIEW").containsEntry("review","true");
		assertThat(owner().queryForObject("SELECT count(*) FROM evaluation_preparation_results WHERE analysis_id=? AND preparation_status='READY'",Long.class,inputs.analysis())).isZero();
	}

    static final String LATEST_REVIEW_GUARD="V202611161900_03__allow_notice_methods_v3_scoped_review.sql";
    void installReviewGuard(String resource) throws Exception {
        try(var stream=getClass().getResourceAsStream("/db/migration/"+resource)) {
            String sql=new String(java.util.Objects.requireNonNull(stream).readAllBytes(),StandardCharsets.UTF_8);
            String schema=owner().queryForObject("SELECT current_schema()",String.class);
            owner().execute(sql.replace("${flyway:defaultSchema}",schema));
        }
    }
    @Test void scopedExtractionReviewReproducesOldGuardFailureThenPublishesUnscoredTaskResult() throws Exception {
        var file=replayManifest(manifestFile("3_ready_with_evidence.json"));var port=JSON.treeToValue(file.get("be3Port"),NoticeFixedInputSource.FixedInput.class);
        var parent=evidenceManifestParent(file);
        try {
            installReviewGuard("V202611140130_03__allow_adopted_input_source_review_result.sql");
            var before=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(parent,port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,true);
            assertThatThrownBy(()->saveAndFinalizeAsApp(before.analysis(),before::persistWith)).hasMessageContaining("Not-scored result/plan mismatch");
        } finally { installReviewGuard(LATEST_REVIEW_GUARD); }
        var after=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(parent,port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,true);
        assertThat(saveAndFinalizeAsApp(after.analysis(),after::persistWith)).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
        assertThat(published(after.analysis())).containsEntry("status","SUCCEEDED").containsEntry("kind","NOT_SCORED").containsEntry("scoring",0L);
        assertThat(owner().queryForMap("SELECT eligibility_summary::text eligibility,model_output_json->'officialScores' AS official_score FROM company_opportunity_analyses WHERE id=?",after.analysis()))
            .containsEntry("eligibility","SOURCE_REVIEW_REQUIRED").containsEntry("official_score",null);
        assertThat(owner().queryForObject("SELECT count(*) FROM requirement_results WHERE analysis_id=?",Long.class,after.analysis())).isPositive();
        assertThat(owner().queryForList("SELECT DISTINCT not_evaluated_reason FROM evaluation_preparation_results WHERE analysis_id=?",String.class,after.analysis()))
            .containsExactly("SOURCE_REVIEW_REQUIRED");
    }
    @Test void scopedExtractionCannotPublishWithUnvalidatedExtractionOrUnknownOrTaskScope() throws Exception {
        var file=replayManifest(manifestFile("3_ready_with_evidence.json"));var port=JSON.treeToValue(file.get("be3Port"),NoticeFixedInputSource.FixedInput.class);
        for(String scope:List.of("WHOLE_INPUT","TASK_FIT","UNKNOWN")) {
            var inputs=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(evidenceManifestParent(file),port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,true,scope);
            assertThatThrownBy(()->saveAndFinalizeAsApp(inputs.analysis(),inputs::persistWith)).hasMessageContaining("Not-scored result/plan mismatch");
            assertThat(owner().queryForObject("SELECT count(*) FROM current_recommendations WHERE analysis_id=?",Long.class,inputs.analysis())).isZero();
        }
        var inputs=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(evidenceManifestParent(file),port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,false,true);
        assertThatThrownBy(()->saveAndFinalizeAsApp(inputs.analysis(),inputs::persistWith)).hasMessageContaining("Not-scored result/plan mismatch");
    }
    @Test void adoptedScopedReviewReproducesPreviousGuardFailureThenPublishesUnscoredTaskResult() throws Exception {
        var file=replayManifest(manifestFile("3_ready_with_evidence.json"));var port=JSON.treeToValue(file.get("be3Port"),NoticeFixedInputSource.FixedInput.class);
        var parent=evidenceManifestParent(file);
        try {
            installReviewGuard("V202611141100_03__allow_scoped_extraction_review_result.sql");
            var before=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(parent,port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,true,"ELIGIBILITY","notice-methods-v2","notice-methods-response-v2-scoped");
            assertThatThrownBy(()->saveAndFinalizeAsApp(before.analysis(),before::persistWith)).hasMessageContaining("Not-scored result/plan mismatch");
        } finally { installReviewGuard(LATEST_REVIEW_GUARD); }
        var after=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(parent,port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,true,"ELIGIBILITY","notice-methods-v2","notice-methods-response-v2-scoped");
        assertThat(saveAndFinalizeAsApp(after.analysis(),after::persistWith)).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
        assertThat(published(after.analysis())).containsEntry("status","SUCCEEDED").containsEntry("kind","NOT_SCORED").containsEntry("scoring",0L);
        assertThat(owner().queryForMap("SELECT eligibility_summary::text eligibility,model_output_json->'officialScores' AS official_score,result_summary_json#>>'{flags,needs_source_review}' review FROM company_opportunity_analyses WHERE id=?",after.analysis()))
            .containsEntry("eligibility","SOURCE_REVIEW_REQUIRED").containsEntry("official_score",null).containsEntry("review","true");
        assertThat(owner().queryForList("SELECT DISTINCT not_evaluated_reason FROM evaluation_preparation_results WHERE analysis_id=?",String.class,after.analysis()))
            .containsExactly("SOURCE_REVIEW_REQUIRED");
    }
    @Test void adoptedScopedReviewCannotPublishWholeTaskUnknownOrUnvalidatedResults() throws Exception {
        var file=replayManifest(manifestFile("3_ready_with_evidence.json"));var port=JSON.treeToValue(file.get("be3Port"),NoticeFixedInputSource.FixedInput.class);
        for(String scope:List.of("WHOLE_INPUT","TASK_FIT","UNKNOWN")) {
            var inputs=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(evidenceManifestParent(file),port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,true,scope,"notice-methods-v2","notice-methods-response-v2-scoped");
            assertThatThrownBy(()->saveAndFinalizeAsApp(inputs.analysis(),inputs::persistWith)).hasMessageContaining("Not-scored result/plan mismatch");
            assertThat(owner().queryForObject("SELECT count(*) FROM current_recommendations WHERE analysis_id=?",Long.class,inputs.analysis())).isZero();
        }
        var unvalidated=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(evidenceManifestParent(file),port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,false,true,"ELIGIBILITY","notice-methods-v2","notice-methods-response-v2-scoped");
        assertThatThrownBy(()->saveAndFinalizeAsApp(unvalidated.analysis(),unvalidated::persistWith)).hasMessageContaining("Not-scored result/plan mismatch");
        // An unknown method/schema pair cannot borrow the exception.
        var foreign=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(evidenceManifestParent(file),port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,true,"ELIGIBILITY","notice-methods-v2","notice-methods-response-v1");
        assertThatThrownBy(()->saveAndFinalizeAsApp(foreign.analysis(),foreign::persistWith)).hasMessageContaining("Not-scored result/plan mismatch");
    }
    @Test void adoptedV2WithoutIssuesPublishesEligibilityOnlyLikeV1ButNotBeforeThisGuard() throws Exception {
        var file=replayManifest(manifestFile("3_ready_with_evidence.json"));var port=JSON.treeToValue(file.get("be3Port"),NoticeFixedInputSource.FixedInput.class);
        var parent=evidenceManifestParent(file);
        try {
            installReviewGuard("V202611141100_03__allow_scoped_extraction_review_result.sql");
            var before=v2EligibilityOnly(parent,port,"NONE");
            assertThatThrownBy(()->saveAndFinalizeAsApp(before.analysis(),before::persistWith)).hasMessageContaining("Eligibility-only result/plan mismatch");
        } finally { installReviewGuard(LATEST_REVIEW_GUARD); }
        var after=v2EligibilityOnly(parent,port,"NONE");
        assertThat(saveAndFinalizeAsApp(after.analysis(),after::persistWith)).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
        assertThat(published(after.analysis())).containsEntry("status","SUCCEEDED").containsEntry("kind","ELIGIBILITY_ONLY").containsEntry("scoring",0L);
    }
    /** notice-methods-v3(11-16): v2와 같은 자리에서만 허용된다. 직전 가드(v2까지)에서는 거절, 새 가드에서는 미평가·자격 전용 결과가 게시된다. */
    @Test void noticeMethodsV3IsAllowedOnlyByTheV3Guard() throws Exception {
        var file=replayManifest(manifestFile("3_ready_with_evidence.json"));var port=JSON.treeToValue(file.get("be3Port"),NoticeFixedInputSource.FixedInput.class);
        var parent=evidenceManifestParent(file);
        try {
            installReviewGuard("V202611141500_03__allow_adopted_scoped_review_result.sql");
            var before=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(parent,port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,true,"ELIGIBILITY","notice-methods-v3","notice-methods-response-v2-scoped");
            assertThatThrownBy(()->saveAndFinalizeAsApp(before.analysis(),before::persistWith)).hasMessageContaining("Not-scored result/plan mismatch");
        } finally { installReviewGuard(LATEST_REVIEW_GUARD); }
        var scoped=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(parent,port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,true,"ELIGIBILITY","notice-methods-v3","notice-methods-response-v2-scoped");
        assertThat(saveAndFinalizeAsApp(scoped.analysis(),scoped::persistWith)).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
        assertThat(published(scoped.analysis())).containsEntry("kind","NOT_SCORED");
        var eligibilityOnly=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(parent,port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,false,"NONE","notice-methods-v3","notice-methods-response-v2-scoped");
        assertThat(saveAndFinalizeAsApp(eligibilityOnly.analysis(),eligibilityOnly::persistWith)).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
        assertThat(published(eligibilityOnly.analysis())).containsEntry("kind","ELIGIBILITY_ONLY");
        var foreign=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(parent,port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,true,"ELIGIBILITY","notice-methods-v3","notice-methods-response-v1");
        assertThatThrownBy(()->saveAndFinalizeAsApp(foreign.analysis(),foreign::persistWith)).hasMessageContaining("Not-scored result/plan mismatch");
    }
    @Test void adoptedV2WithIssuesUnresolvedOrPartialDocumentsCannotPublishEligibilityOnly() throws Exception {
        var file=replayManifest(manifestFile("3_ready_with_evidence.json"));var port=JSON.treeToValue(file.get("be3Port"),NoticeFixedInputSource.FixedInput.class);
        for(String shape:List.of("ELIGIBILITY","OFFICIAL_SCORING","UNRESOLVED","PARTIAL_DOC")) {
            var inputs=v2EligibilityOnly(evidenceManifestParent(file),port,shape);
            assertThatThrownBy(()->saveAndFinalizeAsApp(inputs.analysis(),inputs::persistWith)).as(shape).hasMessageContaining("Eligibility-only result/plan mismatch");
            assertThat(owner().queryForObject("SELECT count(*) FROM current_recommendations WHERE analysis_id=?",Long.class,inputs.analysis())).isZero();
        }
    }
    static Be3FinalizeAnalysisMigrationTest.EligibilityOnlyInputs v2EligibilityOnly(UUID parent,NoticeFixedInputSource.FixedInput port,String shape) throws Exception {
        return Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(parent,port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,true,false,shape,
            "notice-methods-v2","notice-methods-response-v2-scoped");
    }
    @Test void officialConflictWithSatisfiedEligibilityPublishesNotScoredWithSourceReviewReason() throws Exception {
        var file=replayManifest(manifestFile("3_ready_with_evidence.json"));var port=JSON.treeToValue(file.get("be3Port"),NoticeFixedInputSource.FixedInput.class);
        var inputs=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(evidenceManifestParent(file),port,"SATISFIED",TaskMode.NORMAL,true,true,true,"OFFICIAL_SCORING");
        assertThat(saveAndFinalizeAsApp(inputs.analysis(),inputs::persistWith)).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
        assertThat(published(inputs.analysis())).containsEntry("status","SUCCEEDED").containsEntry("kind","NOT_SCORED").containsEntry("scoring",0L);
        assertThat(owner().queryForMap("SELECT eligibility_summary::text eligibility,model_output_json->'officialScores' AS official_score,result_summary_json#>>'{flags,needs_source_review}' review FROM company_opportunity_analyses WHERE id=?",inputs.analysis()))
            .containsEntry("eligibility","SATISFIED").containsEntry("official_score",null).containsEntry("review","true");
        assertThat(owner().queryForList("SELECT DISTINCT not_evaluated_reason FROM evaluation_preparation_results WHERE analysis_id=?",String.class,inputs.analysis()))
            .containsExactly("SOURCE_REVIEW_REQUIRED");
        assertThat(owner().queryForObject("SELECT count(*) FROM requirement_results WHERE analysis_id=?",Long.class,inputs.analysis())).isPositive();
    }

	@Test void 채택입력_방식보완이_미검증이면_원문확인_게시를_허용하지_않는다() throws Exception {
		var file=replayManifest(manifestFile("3_ready_with_evidence.json"));var port=JSON.treeToValue(file.get("be3Port"),NoticeFixedInputSource.FixedInput.class);
		var inputs=Be3FinalizeAnalysisMigrationTest.eligibilityOnlyInputs(evidenceManifestParent(file),port,"SOURCE_REVIEW_REQUIRED",TaskMode.NORMAL,true,false);
		assertThatThrownBy(()->saveAndFinalizeAsApp(inputs.analysis(),inputs::persistWith)).hasMessageContaining("Eligibility-only result/plan mismatch");
		assertThat(owner().queryForObject("SELECT count(*) FROM current_recommendations WHERE analysis_id=?",Long.class,inputs.analysis())).isZero();
	}

	@Test void 채점_대상이_없는_미평가_결과는_앱_로그인_역할로_저장되고_최종화되어_게시된다() throws Exception {
		var draft = Be3FinalizeAnalysisMigrationTest.scoredInputs(false);

		var outcome = saveAndFinalizeAsApp(draft.analysis(), draft::persistWith);

		assertThat(outcome).isEqualTo(AnalysisFinalizationRepository.Outcome.PUBLISHED);
		assertThat(published(draft.analysis())).containsEntry("status", "SUCCEEDED").containsEntry("outcome", "PUBLISHED")
			.containsEntry("kind", "NOT_SCORED").containsEntry("adopted", draft.planRow().toString()).containsEntry("plan_row", draft.planRow().toString())
			.containsEntry("recommendations", 1L).containsEntry("scoring", 0L).containsEntry("reason", null);
		assertThat(owner().queryForObject("""
			SELECT count(*) FROM evaluation_preparation_results WHERE analysis_id=? AND preparation_status='NOT_EVALUATED' AND not_evaluated_reason='NOT_SCORED_ITEM'""",
			Long.class, draft.analysis())).as("채점 대상이 없어 모든 평가 항목은 미평가").isEqualTo((long) draft.criteriaCount());
	}

	static String sqlState(Throwable e) {
		for (Throwable t = e; t != null; t = t.getCause())
			if (t instanceof SQLException sql) return sql.getSQLState();
		return null;
	}
}
