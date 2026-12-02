package a509.sai42.reanalysis;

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

import a509.sai42.common.outbox.OutboxDelivery;
import a509.sai42.common.outbox.OutboxSupport;
import a509.sai42.common.outbox.ReanalysisRequestGateway;
import a509.sai42.notice.outbox.NoticeOutboxDispatcher;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.version.NoticeInputComponents;
import a509.sai42.notice.version.NoticeInputComponents.Component;
import a509.sai42.notice.version.NoticeInputComponents.Status;
import a509.sai42.notice.version.NoticeRevisionWriter;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftRevision;
import a509.sai42.reanalysis.adapter.ReanalysisRequestGatewayAdapter;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.Producer;
import a509.sai42.reanalysis.api.ReanalysisRequestService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.PublicationRegressionFixture;
import tools.jackson.databind.json.JsonMapper;

/**
 * 체크리스트 §9: 139 {@code NOTICE_CORRECTION_DRAFTED} → BE3 {@code OBSERVED} → 139 {@code DELIVERED}.
 * BE2 writer가 남긴 실제 행을 BE2 발송기와 BE3 접수 어댑터(운영과 같은 REQUIRES_NEW)로 보낸다.
 * <p>공용 {@link OutboxDelivery}의 {@code OBSERVED}(작업 ID null) 허용(BE1)은 반영됐다. 건너뜀 없이 항상 실행해,
 * 허용이 되돌려지면 이 테스트가 실패한다(11-09 전환기 테스트 정리).
 */
@IntegrationTest
class CorrectionDraftDeliveryIntegrationTest {

	private static final Instant T = Instant.parse("2026-11-08T03:00:00Z");
	private static final String LIST_SHA = "c".repeat(64);
	private static final String BASIS_SHA = "d".repeat(64);

	@Autowired OutboxSupport support;
	@Autowired JsonMapper jsonMapper;
	@Autowired NoticeRevisionWriter revisions;
	@Autowired ReanalysisRequestService requests;
	@Autowired TransactionTemplate tx;
	@Autowired PlatformTransactionManager txManager;
	@Autowired JdbcTemplate jdbc;

	PublicationRegressionFixture fixture;

	@BeforeEach
	void setUp() {
		fixture = new PublicationRegressionFixture(jdbc, tx);
		// 다른 테스트가 남긴 대기 행이 이번 선점에 끼지 않게 미룬다
		jdbc.update("UPDATE notice_outbox_events SET next_retry_at = now() + interval '1 day' WHERE delivery_status = 'QUEUED'");
	}

	@Test
	void 두_basis_행이_작업_없이_OBSERVED로_전달_완료되고_재전달과_입력_변경을_구분한다() {
		UUID notice = publishedNotice();
		UUID sharedAnalysis = publishedAnalysis(notice, "COMPANY_SHARED");
		long jobsBefore = count("SELECT count(*) FROM analysis_jobs");

		tx.execute(s -> revisions.createOrRefreshDraft(draft(notice, listOnly())));
		List<Map<String, Object>> rows = rows(notice);
		assertThat(rows).hasSize(2);
		dispatcher().dispatch();

		for (Map<String, Object> row : rows(notice)) {
			assertThat(row).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "OBSERVED")
				.containsEntry("analysis_job_id", null);
			assertThat(count("""
				SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id = ? AND disposition = 'OBSERVED'
				  AND analysis_job_id IS NULL AND trigger_type = 'NOTICE_CORRECTION_DRAFTED'""", row.get("id"))).isEqualTo(1L);
		}
		// COMPANY_SHARED 행만 그 basis의 게시 분석을 관측한다(PUBLIC_ONLY 행은 대상 0건). 게시는 유지된다.
		assertThat(count("SELECT count(*) FROM analysis_correction_observations WHERE analysis_id = ?", sharedAnalysis))
			.isEqualTo(1L);
		assertThat(fixture.status(sharedAnalysis)).isEqualTo("VISIBLE");
		assertThat(count("SELECT count(*) FROM analysis_jobs")).isEqualTo(jobsBefore);

		// 재전달(같은 dispatchRequestId): 관측 중복 없이 다시 OBSERVED
		UUID redelivered = (UUID) rows.getFirst().get("id");
		jdbc.update("""
			UPDATE notice_outbox_events SET delivery_status = 'QUEUED', disposition = NULL, delivered_at = NULL,
			    next_retry_at = NULL WHERE id = ?""", redelivered);
		dispatcher().dispatch();
		assertThat(row(redelivered)).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "OBSERVED");
		assertThat(count("SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id = ?", redelivered)).isEqualTo(1L);
		assertThat(count("SELECT count(*) FROM analysis_correction_observations WHERE analysis_id = ?", sharedAnalysis))
			.isEqualTo(1L);

		// 같은 DRAFT의 입력 변경: 새 두 행 → 새 관측 1건 추가
		tx.execute(s -> revisions.createOrRefreshDraft(draft(notice, withBasisAmount())));
		assertThat(rows(notice)).hasSize(4);
		dispatcher().dispatch();
		assertThat(rows(notice)).allSatisfy(r -> assertThat(r).containsEntry("delivery_status", "DELIVERED")
			.containsEntry("disposition", "OBSERVED").containsEntry("analysis_job_id", null));
		assertThat(count("SELECT count(*) FROM analysis_correction_observations WHERE analysis_id = ?", sharedAnalysis))
			.isEqualTo(2L);
		assertThat(fixture.status(sharedAnalysis)).isEqualTo("VISIBLE");
		assertThat(count("SELECT count(*) FROM analysis_jobs")).isEqualTo(jobsBefore);
	}

	// ---- 도우미 ----

	/** 운영 어댑터는 REQUIRES_NEW 프록시다. 같은 경계를 직접 감싸 OutboxDelivery 생성 실패도 접수 TX를 되돌리게 한다. */
	private NoticeOutboxDispatcher dispatcher() {
		ReanalysisRequestGatewayAdapter adapter = new ReanalysisRequestGatewayAdapter(requests, id -> Producer.BE2);
		TransactionTemplate requiresNew = new TransactionTemplate(txManager);
		requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		ReanalysisRequestGateway gateway = (request, originalJson) -> requiresNew.execute(s -> adapter.submit(request, originalJson));
		return new NoticeOutboxDispatcher(support,
			new StaticListableBeanFactory(Map.of("gateway", gateway)).getBeanProvider(ReanalysisRequestGateway.class),
			jsonMapper, false);
	}

	/** 공개 공고 v1과 직속 신청 단위 v1. 게시 분석은 신청 단위에 둔다. */
	private UUID publishedNotice() {
		UUID parent = fixture.revision(null);
		fixture.revision(parent);
		return jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id = ?", UUID.class, parent);
	}

	private UUID publishedAnalysis(UUID notice, String basis) {
		UUID unitRevision = jdbc.queryForObject("""
			SELECT u.id FROM opportunity_revision u JOIN opportunity_revision p ON p.id = u.parent_opportunity_revision_id
			WHERE p.opportunity_id = ?""", UUID.class, notice);
		return fixture.publish(fixture.profile(fixture.company(), basis), basis, unitRevision);
	}

	private List<Map<String, Object>> rows(UUID notice) {
		return jdbc.queryForList("""
			SELECT * FROM notice_outbox_events WHERE opportunity_id = ? AND trigger_type = 'NOTICE_CORRECTION_DRAFTED'
			ORDER BY created_at, data_basis""", notice);
	}

	private Map<String, Object> row(UUID id) {
		return jdbc.queryForMap("SELECT * FROM notice_outbox_events WHERE id = ?", id);
	}

	private long count(String sql, Object... args) {
		return jdbc.queryForObject(sql, Long.class, args);
	}

	private static NoticeInputComponents listOnly() {
		return NoticeInputComponents.listItemOnly(NoticeInputComponents.SCHEMA_G2B_SERVC_V1, LIST_SHA);
	}

	private static NoticeInputComponents withBasisAmount() {
		return NoticeInputComponents.of(NoticeInputComponents.SCHEMA_G2B_SERVC_V1, LIST_SHA, Component.collected(BASIS_SHA),
			Component.of(Status.NOT_COLLECTED), Component.of(Status.NOT_COLLECTED));
	}

	private static DraftRevision draft(UUID notice, NoticeInputComponents input) {
		return new DraftRevision(notice, "001", null, "용역", "정정 관측 통합", null, input, "test-structure",
			"canonical-001", Map.of(), List.of(), QualityState.initialCollecting(), T);
	}
}
