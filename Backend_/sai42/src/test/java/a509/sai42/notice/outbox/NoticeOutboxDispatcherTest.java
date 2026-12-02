package a509.sai42.notice.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.outbox.OutboxDelivery;
import a509.sai42.common.outbox.OutboxSupport;
import a509.sai42.common.outbox.ReanalysisRequest;
import a509.sai42.common.outbox.ReanalysisRequestGateway;
import a509.sai42.notice.outbox.NoticeOutboxWriter.Recorded;
import a509.sai42.notice.outbox.NoticeOutboxWriter.VersionCreated;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE2 공고 outbox 발송기. BE3 접수 연결부는 가짜 구현으로 바꿔 끼운다. 두 basis 행은 각각 독립적으로 전달 결과를 기록한다.
 */
@IntegrationTest
class NoticeOutboxDispatcherTest {

	private static final Instant T = Instant.parse("2026-11-03T18:00:00Z");

	@Autowired
	OutboxSupport support;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	NoticeOutboxWriter writer;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	JdbcTemplate jdbc;

	UUID opportunityId;
	UUID revisionId;

	@BeforeEach
	void setUp() {
		// 다른 테스트가 남긴 대기 행이 이번 선점(오래된 순 20건)에 끼지 않게 미룬다
		jdbc.update("UPDATE notice_outbox_events SET next_retry_at = now() + interval '1 day' "
			+ "WHERE delivery_status = 'QUEUED'");
		opportunityId = IdGenerator.newId();
		revisionId = IdGenerator.newId();
		String noticeNo = "R26DSP" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunityId, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
	}

	@Test
	void 접수되면_두_basis_행_각각에_DELIVERED와_작업_ID를_남기고_본문과_원문을_그대로_넘긴다() {
		Recorded recorded = record();
		List<ReanalysisRequest> received = new ArrayList<>();
		List<String> originals = new ArrayList<>();

		dispatcher((request, originalJson) -> {
			received.add(request);
			originals.add(originalJson);
			return new OutboxDelivery(UUID.randomUUID(), "CREATED");
		}).dispatch();

		for (UUID id : List.of(recorded.publicOnlyDispatchId(), recorded.companySharedDispatchId())) {
			Map<String, Object> row = row(id);
			assertThat(row).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "CREATED");
			assertThat(row.get("analysis_job_id")).isNotNull();
			assertThat(row.get("lease_token")).isNull();
		}
		assertThat(received).hasSize(2);
		assertThat(received).extracting(ReanalysisRequest::dataBasis).containsExactlyInAnyOrder("PUBLIC_ONLY",
			"COMPANY_SHARED");
		assertThat(received).extracting(ReanalysisRequest::dispatchRequestId)
			.containsExactlyInAnyOrder(recorded.publicOnlyDispatchId(), recorded.companySharedDispatchId());
		for (int i = 0; i < received.size(); i++) {
			assertThat(received.get(i).trigger()).isEqualTo("NOTICE_VERSION_CREATED");
			assertThat(received.get(i).sourceVersions().noticeVersionNo()).isEqualTo(1L);
			assertThat(originals.get(i)).isEqualTo(jdbc.queryForObject(
				"SELECT payload_json::text FROM notice_outbox_events WHERE id = ?", String.class,
				received.get(i).dispatchRequestId()));
		}
	}

	@Test
	void STALE_IGNORED만_작업_ID_없이_DELIVERED로_닫을_수_있다() {
		Recorded recorded = record();
		String deliver = """
			UPDATE notice_outbox_events SET delivery_status = 'DELIVERED', disposition = ?, delivered_at = now(),
			       analysis_job_id = NULL WHERE id = ?
			""";

		jdbc.update(deliver, "STALE_IGNORED", recorded.publicOnlyDispatchId());
		assertThat(row(recorded.publicOnlyDispatchId())).containsEntry("disposition", "STALE_IGNORED");
		org.assertj.core.api.Assertions.assertThatThrownBy(
				() -> jdbc.update(deliver, "CREATED", recorded.companySharedDispatchId()))
			.isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
	}

	@Test
	void 접수에_실패하면_그_행만_재시도_대기로_두고_다른_basis_행은_독립적으로_기록한다() {
		Recorded recorded = record();

		dispatcher((request, originalJson) -> {
			if ("PUBLIC_ONLY".equals(request.dataBasis())) {
				throw new IllegalStateException("BE3 접수 실패");
			}
			return new OutboxDelivery(UUID.randomUUID(), "CREATED");
		}).dispatch();

		Map<String, Object> failed = row(recorded.publicOnlyDispatchId());
		assertThat(failed).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 1);
		assertThat(failed.get("next_retry_at")).isNotNull();
		assertThat(failed.get("last_error").toString()).contains("BE3 접수 실패");
		assertThat(row(recorded.companySharedDispatchId())).containsEntry("delivery_status", "DELIVERED");
	}

	@Test
	void 본문을_읽지_못하면_접수_실패와_구분되는_코드로_기록하고_접수를_부르지_않는다() {
		UUID broken = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO notice_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, opportunity_id,
			    data_basis, trigger_type, change_type, source_notice_version_no, payload_json, occurred_at)
			VALUES (?, 'BE2', 'notice.version.created.v1', 'NOTICE_VERSION', ?, ?, 'PUBLIC_ONLY', 'NOTICE_VERSION_CREATED',
			        'ADDED', 1, '{"dispatchRequestId": "not-a-uuid"}'::jsonb, ?)
			""", broken, revisionId, opportunityId, Timestamp.from(T));
		List<ReanalysisRequest> received = new ArrayList<>();

		dispatcher((request, originalJson) -> {
			received.add(request);
			return new OutboxDelivery(UUID.randomUUID(), "CREATED");
		}).dispatch();

		assertThat(received).isEmpty();
		Map<String, Object> row = row(broken);
		assertThat(row).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 1);
		assertThat(row.get("last_error").toString()).startsWith("NoticeOutboxPayloadException: "
			+ NoticeOutboxPayloadException.CODE);
	}

	@Test
	void 접수_연결부가_없으면_선점하지_않고_QUEUED와_시도_0을_유지한다() {
		Recorded recorded = record();

		dispatcher(null).dispatch();

		assertThat(row(recorded.publicOnlyDispatchId())).containsEntry("delivery_status", "QUEUED")
			.containsEntry("attempt_count", 0).containsEntry("lease_token", null);
	}

	@Test
	void READY_접수_전에는_채택_변경_행을_선점하지_않고_스위치를_켜면_보낸다() {
		UUID unitRevision = IdGenerator.newId();
		Recorded changed = transactionTemplate.execute(status -> writer.recordAnalysisInputChanged(
			new NoticeOutboxWriter.AnalysisInputChanged(opportunityId, unitRevision, 1, 2, T)));
		List<String> triggers = new ArrayList<>();

		dispatcher((request, originalJson) -> {
			triggers.add(request.trigger());
			return new OutboxDelivery(UUID.randomUUID(), "CREATED");
		}, false).dispatch();
		assertThat(row(changed.publicOnlyDispatchId())).containsEntry("delivery_status", "QUEUED")
			.containsEntry("attempt_count", 0).containsEntry("source_pointer_seq", 2L);
		assertThat(triggers).doesNotContain("NOTICE_ANALYSIS_INPUT_CHANGED");

		dispatcher((request, originalJson) -> {
			triggers.add(request.trigger());
			return new OutboxDelivery(UUID.randomUUID(), "CREATED");
		}, true).dispatch();
		assertThat(row(changed.publicOnlyDispatchId())).containsEntry("delivery_status", "DELIVERED");
		assertThat(triggers).contains("NOTICE_ANALYSIS_INPUT_CHANGED");
		// 같은 pointerSeq 재기록은 새 행 없음
		Recorded again = transactionTemplate.execute(status -> writer.recordAnalysisInputChanged(
			new NoticeOutboxWriter.AnalysisInputChanged(opportunityId, unitRevision, 1, 2, T)));
		assertThat(again.publicOnlyDispatchId()).isEqualTo(changed.publicOnlyDispatchId());
		assertThat(again.created()).isFalse();
	}

	private Recorded record() {
		return transactionTemplate.execute(status -> writer.recordVersionCreated(
			new VersionCreated(opportunityId, revisionId, 1, T)));
	}

	// gateway가 null이면 BE3 접수 빈이 없는 상태
	private NoticeOutboxDispatcher dispatcher(ReanalysisRequestGateway gateway) {
		return dispatcher(gateway, false);
	}

	private NoticeOutboxDispatcher dispatcher(ReanalysisRequestGateway gateway, boolean readyDispatchEnabled) {
		StaticListableBeanFactory beans = gateway == null ? new StaticListableBeanFactory()
			: new StaticListableBeanFactory(Map.of("gateway", gateway));
		return new NoticeOutboxDispatcher(support, beans.getBeanProvider(ReanalysisRequestGateway.class), jsonMapper,
			readyDispatchEnabled);
	}

	private Map<String, Object> row(UUID id) {
		return jdbc.queryForMap("SELECT * FROM notice_outbox_events WHERE id = ?", id);
	}
}
