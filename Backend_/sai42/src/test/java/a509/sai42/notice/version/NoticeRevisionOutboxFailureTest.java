package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.notice.outbox.NoticeOutboxWriter;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftOutcome;
import a509.sai42.support.IntegrationTest;

/**
 * 139 기록 시점과 실패 원자성을 실제 DB로 검증한다(BE3 회신 2026-11-04).
 * DRAFT 생성은 139 기록기를 부르지 않고, 최종화 중 139 기록이 실패하면 FINALIZED 전이도 남지 않는다.
 */
@IntegrationTest
class NoticeRevisionOutboxFailureTest {

	private static final Instant T = Instant.parse("2026-11-04T09:00:00Z");

	@MockitoSpyBean
	NoticeOutboxWriter outbox;

	@Autowired
	NoticeRevisionWriter writer;

	@Autowired
	NoticeRevisionFinalizer finalizer;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@AfterEach
	void tearDown() {
		reset(outbox);
	}

	@Test
	void DRAFT_생성은_139_기록기를_부르지_않는다() {
		UUID opportunityId = NoticeRevisionIdempotencyTest.opportunity(jdbc);

		tx.execute(status -> writer.createDraftIfAbsent(NoticeRevisionIdempotencyTest.draft(opportunityId, "000", "in-1")));

		verify(outbox, never()).recordVersionCreated(any());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_outbox_events WHERE opportunity_id = ?",
			Integer.class, opportunityId)).isZero();
	}

	@Test
	void 최종화_중_139_기록이_실패하면_FINALIZED도_롤백되고_003_015는_DRAFT_그대로_남는다() {
		UUID opportunityId = NoticeRevisionIdempotencyTest.opportunity(jdbc);
		DraftOutcome draft = tx.execute(status -> writer.createDraftIfAbsent(
			NoticeRevisionIdempotencyTest.draft(opportunityId, "000", "in-1")));
		doThrow(new IllegalStateException("outbox 기록 실패")).when(outbox).recordVersionCreated(any());

		assertThatThrownBy(() -> tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T)))
			.isInstanceOf(IllegalStateException.class).hasMessageContaining("outbox 기록 실패");

		Map<String, Object> revision = jdbc.queryForMap(
			"SELECT revision_status, finalized_at FROM opportunity_revision WHERE id = ?", draft.revisionId());
		assertThat(revision.get("revision_status")).isEqualTo("DRAFT");
		assertThat(revision.get("finalized_at")).isNull();
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM processing_run r JOIN opportunity_revision v ON v.id = r.opportunity_revision_id
			WHERE v.opportunity_id = ?
			""", Integer.class, opportunityId)).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_outbox_events WHERE opportunity_id = ?",
			Integer.class, opportunityId)).isZero();
	}
}
