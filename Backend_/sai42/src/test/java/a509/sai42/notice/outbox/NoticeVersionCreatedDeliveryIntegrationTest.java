package a509.sai42.notice.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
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
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.Producer;
import a509.sai42.reanalysis.api.ReanalysisRequestService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.PublicationRegressionFixture;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 생성 139({@code NOTICE_VERSION_CREATED}) 회귀(11-09 트리거별 대조에서 빠진 사례). 운영 QUEUED 46행이 이 트리거다.
 * BE2가 운영과 같이 신청 단위 버전으로 기록한 두 basis 행(`ApplicationUnitWriter`: 단위 002·단위 003)을 BE2 발송기와 BE3 접수 어댑터(운영과 같은 REQUIRES_NEW)로 보낸다.
 * 명시 대상은 그 신청 단위이며 124 서비스 범위를 본다(BE2).
 */
@IntegrationTest
class NoticeVersionCreatedDeliveryIntegrationTest {

	private static final Instant T = Instant.parse("2026-11-09T08:00:00Z");

	@Autowired OutboxSupport support;
	@Autowired JsonMapper jsonMapper;
	@Autowired NoticeOutboxWriter writer;
	@Autowired ReanalysisRequestService requests;
	@Autowired TransactionTemplate tx;
	@Autowired PlatformTransactionManager txManager;
	@Autowired JdbcTemplate jdbc;

	PublicationRegressionFixture fixture;
	UUID company;
	UUID notice;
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
		notice = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id=?", UUID.class, parentRevision);
		unitRevision = fixture.revision(parentRevision);
		unit = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id=?", UUID.class, unitRevision);
	}

	@Test
	void 공고_생성_139는_신청_단위_작업을_만들고_재전달은_같은_작업이다() {
		classify("IN_SERVICE_SCOPE");
		var recorded = tx.execute(s -> writer.recordVersionCreated(new NoticeOutboxWriter.VersionCreated(unit, unitRevision, 1, T)));

		dispatcher().dispatch();

		Map<String, Object> publicRow = row(recorded.publicOnlyDispatchId());
		assertThat(publicRow).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "CREATED")
			.containsEntry("attempt_count", 0);
		UUID job = (UUID) publicRow.get("analysis_job_id");
		assertThat(jdbc.queryForObject("SELECT trigger_type FROM analysis_jobs WHERE id=?", String.class, job)).isEqualTo("NOTICE_VERSION_CREATED");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM analysis_job_items WHERE analysis_job_id=? AND company_id=? AND opportunity_id=? AND data_basis='PUBLIC_ONLY'""",
			Long.class, job, company, unit)).isEqualTo(1L);
		assertThat(row(recorded.companySharedDispatchId())).containsEntry("delivery_status", "DELIVERED");

		// 결과 기록 전 장애로 다시 보내면 같은 작업의 DUPLICATE, 접수 원장은 한 건
		jdbc.update("""
			UPDATE notice_outbox_events SET delivery_status='QUEUED',disposition=NULL,analysis_job_id=NULL,delivered_at=NULL,next_retry_at=NULL
			WHERE id=?""", recorded.publicOnlyDispatchId());
		dispatcher().dispatch();
		assertThat(row(recorded.publicOnlyDispatchId())).containsEntry("disposition", "DUPLICATE").containsEntry("analysis_job_id", job);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id=?", Long.class,
			recorded.publicOnlyDispatchId())).isEqualTo(1L);
	}

	@Test
	void 공고_생성_139도_신청_단위_분류_전이면_실패로_세지_않고_대기한다() {
		var recorded = tx.execute(s -> writer.recordVersionCreated(new NoticeOutboxWriter.VersionCreated(unit, unitRevision, 1, T)));

		dispatcher().dispatch();

		assertThat(row(recorded.publicOnlyDispatchId())).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 0)
			.containsEntry("analysis_job_id", null);
		assertThat(row(recorded.publicOnlyDispatchId()).get("last_error").toString()).contains("CLASSIFICATION_NOT_READY");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id=?", Long.class,
			recorded.publicOnlyDispatchId())).isZero();
	}

	/**
	 * 운영 46행 중 44행 호환(11-09): 신청 단위 A안 이전에 부모 공고 버전 기준으로 기록된 139(payload `affectedNoticeIds`=부모 002)가
	 * 단위 백필 뒤에는 그 공고 버전에 달린 신청 단위로 접수된다. payload·dispatchRequestId는 원문 그대로이고 대상 계산에서만 펼친다.
	 */
	@Test
	void 부모_공고_기준으로_기록된_139도_백필된_신청_단위로_접수되고_재전달은_같은_작업이다() {
		classify("IN_SERVICE_SCOPE");
		var recorded = tx.execute(s -> writer.recordVersionCreated(new NoticeOutboxWriter.VersionCreated(notice, parentRevision, 1, T)));
		String payloadBefore = row(recorded.publicOnlyDispatchId()).get("payload_json").toString();
		assertThat(payloadBefore).contains(notice.toString()).doesNotContain(unit.toString());

		dispatcher().dispatch();

		Map<String, Object> publicRow = row(recorded.publicOnlyDispatchId());
		assertThat(publicRow).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "CREATED")
			.containsEntry("attempt_count", 0);
		UUID job = (UUID) publicRow.get("analysis_job_id");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM analysis_job_items WHERE analysis_job_id=? AND company_id=? AND opportunity_id=?""",
			Long.class, job, company, unit)).isEqualTo(1L);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_items WHERE analysis_job_id=? AND opportunity_id=?",
			Long.class, job, notice)).as("부모 공고는 분석 대상이 아니다").isZero();
		assertThat(row(recorded.publicOnlyDispatchId()).get("payload_json").toString()).isEqualTo(payloadBefore);

		jdbc.update("""
			UPDATE notice_outbox_events SET delivery_status='QUEUED',disposition=NULL,analysis_job_id=NULL,delivered_at=NULL,next_retry_at=NULL
			WHERE id=?""", recorded.publicOnlyDispatchId());
		dispatcher().dispatch();
		assertThat(row(recorded.publicOnlyDispatchId())).containsEntry("disposition", "DUPLICATE").containsEntry("analysis_job_id", job);
	}

	/**
	 * 운영 46행 중 복구 불가 2행 대비(11-09): 원인 공고에 이벤트 버전보다 새 확정 버전이 생기면 옛 버전 기준 139는
	 * 단위 매핑과 관계없이 이전 세대 STALE_IGNORED로 닫힌다(작업 없음, 시도 0). 새 버전은 자기 139로 분석을 연다.
	 */
	@Test
	void 원인_공고에_더_새_확정_버전이_있으면_옛_버전_기준_139는_이전_세대로_닫힌다() {
		UUID lonelyRevision = fixture.revision(null);
		UUID lonely = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id=?", UUID.class, lonelyRevision);
		var old = tx.execute(s -> writer.recordVersionCreated(new NoticeOutboxWriter.VersionCreated(lonely, lonelyRevision, 1, T)));
		UUID newer = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO opportunity_revision(id,opportunity_id,revision_no,notice_title,schema_version,structure_version,input_hash,canonical_hash,
			    canonical_payload,input_source_refs_json,quality_state_json,overall_status,current_transition_seq,history_completeness,revision_status,
			    finalized_at,input_components_json)
			SELECT ?,opportunity_id,2,notice_title,schema_version,structure_version,?,?,canonical_payload,input_source_refs_json,quality_state_json,
			    overall_status,current_transition_seq,history_completeness,'FINALIZED',now(),input_components_json
			FROM opportunity_revision WHERE id=?""", newer, "in-" + newer, "cn-" + newer, lonelyRevision);

		dispatcher().dispatch();

		for (UUID id : java.util.List.of(old.publicOnlyDispatchId(), old.companySharedDispatchId()))
			assertThat(row(id)).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "STALE_IGNORED")
				.containsEntry("analysis_job_id", null).containsEntry("attempt_count", 0);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_items WHERE opportunity_id=?", Long.class, lonely)).isZero();
	}

	// ---- 도우미 ----

	private void classify(String scope) {
		jdbc.update("""
			INSERT INTO opportunity_classifications(id,opportunity_revision_id,scope_status,business_field_codes_json,
			    classification_reason,basis_refs_json,rules_version,canonical_path)
			VALUES(?,?,?,'[]'::jsonb,'test','[]'::jsonb,?,'classification/TECH_SCOPE')""",
			UUID.randomUUID(), unitRevision, scope, a509.sai42.notice.classification.NoticeScopeClassifier.RULES_VERSION);
	}

	private Map<String, Object> row(UUID id) {
		return jdbc.queryForMap("SELECT * FROM notice_outbox_events WHERE id=?", id);
	}

	/** 운영 어댑터는 REQUIRES_NEW 프록시다. 같은 경계를 직접 감싼다. */
	private NoticeOutboxDispatcher dispatcher() {
		ReanalysisRequestGatewayAdapter adapter = new ReanalysisRequestGatewayAdapter(requests, id -> Producer.BE2);
		TransactionTemplate requiresNew = new TransactionTemplate(txManager);
		requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		ReanalysisRequestGateway gateway = (request, originalJson) -> requiresNew.execute(s -> adapter.submit(request, originalJson));
		return new NoticeOutboxDispatcher(support,
			new StaticListableBeanFactory(Map.of("gateway", gateway)).getBeanProvider(ReanalysisRequestGateway.class), jsonMapper, false);
	}
}
