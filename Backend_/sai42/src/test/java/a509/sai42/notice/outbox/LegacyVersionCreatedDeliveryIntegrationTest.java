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
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.Producer;
import a509.sai42.reanalysis.api.ReanalysisRequestService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.PublicationRegressionFixture;
import tools.jackson.databind.json.JsonMapper;

/**
 * A안(신청 단위) 이전에 부모 공고 버전 기준으로 등록된 139 {@code NOTICE_VERSION_CREATED} 행(운영 46행과 같은 모양)을 BE2 발송기·BE3 접수
 * 어댑터로 보낸다. 부모 버전에 신청 단위가 아직 없으면(백필 전·기초금액 불일치) 부모 공고로 대체되지 않고, 공용 미준비로 시도 횟수 없이 대기한다.
 */
@IntegrationTest
class LegacyVersionCreatedDeliveryIntegrationTest {

	private static final Instant T = Instant.parse("2026-11-09T07:00:00Z");

	@Autowired OutboxSupport support;
	@Autowired JsonMapper jsonMapper;
	@Autowired NoticeOutboxWriter writer;
	@Autowired ReanalysisRequestService requests;
	@Autowired TransactionTemplate tx;
	@Autowired PlatformTransactionManager txManager;
	@Autowired JdbcTemplate jdbc;

	UUID parentRevision;
	UUID parent;

	@BeforeEach
	void setUp() {
		jdbc.update("UPDATE notice_outbox_events SET next_retry_at = now() + interval '1 day' WHERE delivery_status = 'QUEUED'");
		PublicationRegressionFixture fixture = new PublicationRegressionFixture(jdbc, tx);
		parentRevision = fixture.revision(null);
		parent = jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id = ?", UUID.class, parentRevision);
	}

	@Test
	void 신청_단위가_없는_부모_기준_139는_부모로_대체되지_않고_실패로_세지_않고_대기한다() {
		tx.executeWithoutResult(s -> writer.recordVersionCreated(
			new NoticeOutboxWriter.VersionCreated(parent, parentRevision, 1, T)));

		dispatcher().dispatch();

		List<Map<String, Object>> rows = rows();
		assertThat(rows).hasSize(2).allSatisfy(r -> {
			assertThat(r).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 0)
				.containsEntry("analysis_job_id", null).containsEntry("disposition", null);
			assertThat(r.get("last_error").toString()).contains("NOTICE_NOT_FINALIZED");
			assertThat(r.get("next_retry_at")).as("다시 보낼 시각").isNotNull();
		});
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id IN (?, ?)",
			Long.class, rows.get(0).get("id"), rows.get(1).get("id"))).as("접수 TX 롤백").isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_job_items WHERE opportunity_id = ?", Long.class, parent))
			.as("부모 공고를 분석 대상으로 쓰지 않음").isZero();

		// 대기가 이어져도 시도 횟수는 그대로다
		jdbc.update("UPDATE notice_outbox_events SET next_retry_at = NULL WHERE opportunity_id = ?", parent);
		dispatcher().dispatch();
		assertThat(rows()).allSatisfy(r -> assertThat(r).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 0));
	}

	private List<Map<String, Object>> rows() {
		return jdbc.queryForList("""
			SELECT * FROM notice_outbox_events WHERE opportunity_id = ? AND trigger_type = 'NOTICE_VERSION_CREATED'
			ORDER BY data_basis""", parent);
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
