package a509.sai42.notice.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.outbox.OutboxSupport;
import a509.sai42.common.outbox.ReanalysisRequestGateway;
import a509.sai42.reanalysis.adapter.ReanalysisRequestGatewayAdapter;
import a509.sai42.reanalysis.api.ReanalysisNoticeSource.ExclusionReason;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.Producer;
import a509.sai42.reanalysis.api.ReanalysisRequestService;
import a509.sai42.support.AdoptionFixture;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.PublicationRegressionFixture;
import tools.jackson.databind.json.JsonMapper;

/**
 * 139 명시 대상의 124 서비스 범위(BE2, 11-09)와 공용 미준비 대기(BE1)를 BE2 발송기·BE3 접수 어댑터로 잇는다.
 * <ul>
 *   <li>범위 밖(OUT_OF_SERVICE_SCOPE): 정상 제외(합의 코드) → 작업 대상 0으로 전달 완료</li>
 *   <li>분류 전: BE2 분류 미준비 → BE3 어댑터가 공용 미준비 예외로 바꿈 → 시도 횟수 그대로 QUEUED, 접수 원장 없음.
 *       분류가 끝나면 다음 발송에서 작업을 만든다</li>
 * </ul>
 */
@IntegrationTest
class ReadyServiceScopeDeliveryIntegrationTest {

	private static final Instant T = Instant.parse("2026-11-09T07:00:00Z");

	@Autowired OutboxSupport support;
	@Autowired JsonMapper jsonMapper;
	@Autowired NoticeReadyEventRecorder ready;
	@Autowired ReanalysisRequestService requests;
	@Autowired TransactionTemplate tx;
	@Autowired PlatformTransactionManager txManager;
	@Autowired JdbcTemplate jdbc;

	PublicationRegressionFixture fixture;
	UUID company;
	UUID parentRevision;
	UUID unit;
	UUID unitRevision;

	@BeforeEach
	void setUp() {
		jdbc.update("UPDATE notice_outbox_events SET next_retry_at = now() + interval '1 day' WHERE delivery_status = 'QUEUED'");
		fixture = new PublicationRegressionFixture(jdbc, tx);
		company = fixture.company();
		fixture.profile(company, "PUBLIC_ONLY");
		UUID user = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
		jdbc.update("INSERT INTO company_members(id,user_id,company_id,company_role,connection_status) VALUES(?,?,?,'ADMIN_CANDIDATE','AFFILIATION_IN_PROGRESS')",
			UUID.randomUUID(), user, company);
		parentRevision = fixture.revision(null);
		unitRevision = fixture.revision(parentRevision);
		unit = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id=?", UUID.class, unitRevision);
		new AdoptionFixture(jdbc, tx).seed(parentRevision);
	}

	@Test
	void 서비스_범위_밖_신청_단위는_합의된_정상_제외로_작업_대상_없이_전달된다() {
		assertThat(ExclusionReason.isAgreed(ExclusionReason.OUT_OF_SERVICE_SCOPE)).isTrue();
		classify("OUT_OF_SERVICE_SCOPE");
		recordReady();

		dispatcher().dispatch();

		assertThat(rows()).hasSize(2).allSatisfy(r -> assertThat(r).containsEntry("delivery_status", "DELIVERED")
			.containsEntry("attempt_count", 0));
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_items WHERE opportunity_id=?", Long.class, unit)).isZero();
	}

	@Test
	void 분류_전_신청_단위는_실패로_세지_않고_대기하다가_분류가_끝나면_작업을_만든다() {
		recordReady();

		dispatcher().dispatch();

		// 분석 대상 기업이 있는 PUBLIC_ONLY 행만 공고 분류를 보게 된다(COMPANY_SHARED 대상 기업이 없으면 조회 없이 대상 0으로 닫힘)
		Map<String, Object> waiting = publicRow();
		assertThat(waiting).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 0)
			.containsEntry("disposition", null).containsEntry("analysis_job_id", null);
		assertThat(waiting.get("last_error").toString()).contains("CLASSIFICATION_NOT_READY");
		assertThat(waiting.get("next_retry_at")).as("다시 보낼 시각").isNotNull();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id=?", Long.class,
			waiting.get("id"))).as("접수 TX 롤백").isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_items WHERE opportunity_id=? AND company_id=?", Long.class, unit, company)).isZero();

		// 미준비가 이어져도 시도 횟수는 그대로다(FAILED로 끝나지 않음)
		jdbc.update("UPDATE notice_outbox_events SET next_retry_at = NULL WHERE id = ?", waiting.get("id"));
		dispatcher().dispatch();
		assertThat(publicRow()).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 0);

		classify("IN_SERVICE_SCOPE");
		jdbc.update("UPDATE notice_outbox_events SET next_retry_at = NULL WHERE opportunity_id = ? AND trigger_type = 'NOTICE_VERSION_READY'", unit);
		dispatcher().dispatch();

		Map<String, Object> publicRow = publicRow();
		assertThat(publicRow).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "CREATED")
			.containsEntry("attempt_count", 0);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_items WHERE analysis_job_id=? AND opportunity_id=? AND company_id=?",
			Long.class, publicRow.get("analysis_job_id"), unit, company)).isEqualTo(1L);
	}

	// ---- 도우미 ----

	private void classify(String scope) {
		jdbc.update("""
			INSERT INTO opportunity_classifications(id,opportunity_revision_id,scope_status,business_field_codes_json,
			    classification_reason,basis_refs_json,rules_version,canonical_path)
			VALUES(?,?,?,'[]'::jsonb,'test','[]'::jsonb,?,'classification/TECH_SCOPE')""",
			UUID.randomUUID(), unitRevision, scope, a509.sai42.notice.classification.NoticeScopeClassifier.RULES_VERSION);
	}

	private void recordReady() {
		UUID transition = jdbc.queryForObject("""
			SELECT t.id FROM processing_run t JOIN opportunity_revision r ON r.id=t.opportunity_revision_id
			WHERE r.id=? AND t.event_type='QUALITY_TRANSITION' AND t.transition_seq=r.current_transition_seq""", UUID.class, parentRevision);
		Integer recorded = tx.execute(s -> ready.recordReady(parentRevision, transition, 1, T));
		assertThat(recorded).isEqualTo(1);
	}

	private Map<String, Object> publicRow() {
		return rows().stream().filter(r -> "PUBLIC_ONLY".equals(r.get("data_basis"))).findFirst().orElseThrow();
	}

	private List<Map<String, Object>> rows() {
		return jdbc.queryForList("SELECT * FROM notice_outbox_events WHERE opportunity_id=? AND trigger_type='NOTICE_VERSION_READY' ORDER BY data_basis", unit);
	}

	/** 운영 어댑터는 REQUIRES_NEW 프록시다. 같은 경계를 직접 감싸 미준비 예외가 접수 TX를 되돌리게 한다. */
	private NoticeOutboxDispatcher dispatcher() {
		ReanalysisRequestGatewayAdapter adapter = new ReanalysisRequestGatewayAdapter(requests, id -> Producer.BE2);
		TransactionTemplate requiresNew = new TransactionTemplate(txManager);
		requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		ReanalysisRequestGateway gateway = (request, originalJson) -> requiresNew.execute(s -> adapter.submit(request, originalJson));
		return new NoticeOutboxDispatcher(support,
			new StaticListableBeanFactory(Map.of("gateway", gateway)).getBeanProvider(ReanalysisRequestGateway.class), jsonMapper, true);
	}
}
