package a509.sai42.notice.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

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
import a509.sai42.support.AdoptionFixture;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.PublicationRegressionFixture;
import tools.jackson.databind.json.JsonMapper;

/**
 * 체크리스트 §7: BE2 READY 139({@code NOTICE_VERSION_READY})·채택 변경 139({@code NOTICE_ANALYSIS_INPUT_CHANGED}) → BE2 발송기 →
 * BE3 접수 어댑터(운영과 같은 REQUIRES_NEW) → 136·111 → 139 전달 결과.
 * <ul>
 *   <li>READY 스위치가 꺼져 있으면 두 트리거 모두 선점하지 않는다.</li>
 *   <li>READY: 부모 공고 품질 전이·채택(S0)이 현재와 같으면 {@code CREATED} + 작업, 대상 기업의 신청 단위 항목이 생긴다. 재전달은 {@code DUPLICATE}.</li>
 *   <li>이전 세대: 발송 전에 채택 포인터가 앞서면 READY는 {@code STALE_IGNORED}·작업 ID 없이 전달 완료된다.</li>
 *   <li>채택 변경: 새 포인터 차수의 이벤트는 {@code CREATED} + 작업.</li>
 * </ul>
 */
@IntegrationTest
class ReadyAdoptionDeliveryIntegrationTest {

	private static final Instant T = Instant.parse("2026-11-08T07:00:00Z");

	@Autowired OutboxSupport support;
	@Autowired JsonMapper jsonMapper;
	@Autowired NoticeReadyEventRecorder ready;
	@Autowired NoticeOutboxWriter writer;
	@Autowired ReanalysisRequestService requests;
	@Autowired TransactionTemplate tx;
	@Autowired PlatformTransactionManager txManager;
	@Autowired JdbcTemplate jdbc;

	PublicationRegressionFixture fixture;
	AdoptionFixture adoptions;
	UUID company;
	UUID parentRevision;
	UUID unit;
	UUID unitRevision;
	AdoptionFixture.Adoption adoption;

	@BeforeEach
	void setUp() {
		jdbc.update("UPDATE notice_outbox_events SET next_retry_at = now() + interval '1 day' WHERE delivery_status = 'QUEUED'");
		fixture = new PublicationRegressionFixture(jdbc, tx);
		adoptions = new AdoptionFixture(jdbc, tx);
		// PUBLIC_ONLY 분석 대상 기업: 활성 관리자 후보 + 확정 공개 프로필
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
		// 139 명시 대상은 124 서비스 범위를 본다(BE2 11-09): 분류 전이면 분류 미준비, 범위 밖이면 제외. 이 사례는 범위 안
		jdbc.update("""
			INSERT INTO opportunity_classifications(id,opportunity_revision_id,scope_status,business_field_codes_json,
			    classification_reason,basis_refs_json,rules_version,canonical_path)
			VALUES(?,?,'IN_SERVICE_SCOPE','[]'::jsonb,'test','[]'::jsonb,?,'classification/TECH_SCOPE')""",
			UUID.randomUUID(), unitRevision, a509.sai42.notice.classification.NoticeScopeClassifier.RULES_VERSION);
		adoption = adoptions.seed(parentRevision);
	}

	@Test
	void READY는_스위치를_켜야_보내고_현재_세대면_작업을_만들며_재전달은_같은_작업이다() {
		recordReady();
		List<Map<String, Object>> rows = rows("NOTICE_VERSION_READY");
		assertThat(rows).hasSize(2).extracting(r -> r.get("data_basis")).containsExactlyInAnyOrder("PUBLIC_ONLY", "COMPANY_SHARED");

		dispatcher(false).dispatch();
		assertThat(rows("NOTICE_VERSION_READY")).allSatisfy(r -> assertThat(r).containsEntry("delivery_status", "QUEUED")
			.containsEntry("attempt_count", 0));

		dispatcher(true).dispatch();
		Map<String, Object> publicRow = row("NOTICE_VERSION_READY", "PUBLIC_ONLY");
		assertThat(publicRow).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "CREATED");
		UUID job = (UUID) publicRow.get("analysis_job_id");
		assertThat(jdbc.queryForObject("SELECT trigger_type FROM analysis_jobs WHERE id=?", String.class, job)).isEqualTo("NOTICE_VERSION_READY");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM analysis_job_items WHERE analysis_job_id=? AND company_id=? AND opportunity_id=? AND data_basis='PUBLIC_ONLY'""",
			Long.class, job, company, unit)).isEqualTo(1L);
		assertThat(row("NOTICE_VERSION_READY", "COMPANY_SHARED")).containsEntry("delivery_status", "DELIVERED")
			.containsEntry("disposition", "CREATED");

		// 결과 기록 전 장애로 다시 보내면 같은 작업의 DUPLICATE
		UUID id = (UUID) publicRow.get("id");
		jdbc.update("""
			UPDATE notice_outbox_events SET delivery_status='QUEUED',disposition=NULL,analysis_job_id=NULL,delivered_at=NULL,next_retry_at=NULL
			WHERE id=?""", id);
		dispatcher(true).dispatch();
		assertThat(row("NOTICE_VERSION_READY", "PUBLIC_ONLY")).containsEntry("disposition", "DUPLICATE").containsEntry("analysis_job_id", job);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id=?", Long.class, id)).isEqualTo(1L);
	}

	@Test
	void 발송_전에_채택이_앞서면_READY는_이전_세대로_닫히고_채택_변경_이벤트가_작업을_만든다() {
		recordReady();
		jdbc.execute(AdoptionFixture.advanceSql(parentRevision, adoption));
		long pointerSeq = ((Number) adoptions.pointer(parentRevision).get("pointer_seq")).longValue();
		assertThat(pointerSeq).isEqualTo(2L);
		tx.execute(s -> writer.recordAnalysisInputChanged(new NoticeOutboxWriter.AnalysisInputChanged(unit, unitRevision, 1, pointerSeq, T)));

		dispatcher(true).dispatch();

		assertThat(rows("NOTICE_VERSION_READY")).allSatisfy(r -> assertThat(r).containsEntry("delivery_status", "DELIVERED")
			.containsEntry("disposition", "STALE_IGNORED").containsEntry("analysis_job_id", null));
		Map<String, Object> changed = row("NOTICE_ANALYSIS_INPUT_CHANGED", "PUBLIC_ONLY");
		assertThat(changed).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "CREATED");
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM analysis_job_items WHERE analysis_job_id=? AND company_id=? AND opportunity_id=?""",
			Long.class, changed.get("analysis_job_id"), company, unit)).isEqualTo(1L);
	}

	// ---- 도우미 ----

	private void recordReady() {
		UUID transition = jdbc.queryForObject("""
			SELECT t.id FROM processing_run t JOIN opportunity_revision r ON r.id=t.opportunity_revision_id
			WHERE r.id=? AND t.event_type='QUALITY_TRANSITION' AND t.transition_seq=r.current_transition_seq""", UUID.class, parentRevision);
		Integer recorded = tx.execute(s -> ready.recordReady(parentRevision, transition, 1, T));
		assertThat(recorded).isEqualTo(1);
	}

	private List<Map<String, Object>> rows(String trigger) {
		return jdbc.queryForList("SELECT * FROM notice_outbox_events WHERE opportunity_id=? AND trigger_type=? ORDER BY data_basis", unit, trigger);
	}

	private Map<String, Object> row(String trigger, String basis) {
		return jdbc.queryForMap("SELECT * FROM notice_outbox_events WHERE opportunity_id=? AND trigger_type=? AND data_basis=?", unit, trigger, basis);
	}

	/** 운영 어댑터는 REQUIRES_NEW 프록시다. 같은 경계를 직접 감싼다. */
	private NoticeOutboxDispatcher dispatcher(boolean readyDispatchEnabled) {
		ReanalysisRequestGatewayAdapter adapter = new ReanalysisRequestGatewayAdapter(requests, id -> Producer.BE2);
		TransactionTemplate requiresNew = new TransactionTemplate(txManager);
		requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		ReanalysisRequestGateway gateway = (request, originalJson) -> requiresNew.execute(st -> adapter.submit(request, originalJson));
		return new NoticeOutboxDispatcher(support,
			new StaticListableBeanFactory(Map.of("gateway", gateway)).getBeanProvider(ReanalysisRequestGateway.class), jsonMapper,
			readyDispatchEnabled);
	}

	@SuppressWarnings("unused")
	private static String random() {
		return Long.toString(ThreadLocalRandom.current().nextLong());
	}
}
