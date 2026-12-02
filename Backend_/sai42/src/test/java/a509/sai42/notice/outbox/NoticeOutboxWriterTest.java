package a509.sai42.notice.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.outbox.ReanalysisRequest;
import a509.sai42.notice.outbox.NoticeOutboxWriter.Recorded;
import a509.sai42.notice.outbox.NoticeOutboxWriter.VersionCreated;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 139 테이블(UNIQUE·CHECK)로 두 basis 행 기록·멱등·트랜잭션 경계를 검증한다.
 * 002·003 행은 테스트 전용 값으로 직접 넣는다(003 canonical·input_hash 계약을 뜻하지 않음).
 */
@IntegrationTest
class NoticeOutboxWriterTest {

	private static final Instant T = Instant.parse("2026-11-03T18:00:00Z");

	@Autowired
	NoticeOutboxWriter writer;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 버전_커밋_트랜잭션에서_PUBLIC_ONLY와_COMPANY_SHARED_두_행을_10_1_본문으로_기록한다() {
		Fixture fixture = fixture(1);

		Recorded recorded = transactionTemplate.execute(status -> writer.recordVersionCreated(fixture.event()));

		assertThat(recorded.created()).isTrue();
		assertThat(recorded.publicOnlyDispatchId()).isNotEqualTo(recorded.companySharedDispatchId());
		List<Map<String, Object>> rows = rows(fixture.opportunityId());
		assertThat(rows).hasSize(2);
		assertThat(rows).extracting(row -> row.get("data_basis")).containsExactlyInAnyOrder("PUBLIC_ONLY",
			"COMPANY_SHARED");
		for (Map<String, Object> row : rows) {
			assertThat(row.get("producer")).isEqualTo("BE2");
			assertThat(row.get("event_type")).isEqualTo("notice.version.created.v1");
			assertThat(row.get("trigger_type")).isEqualTo("NOTICE_VERSION_CREATED");
			assertThat(row.get("change_type")).isEqualTo("ADDED");
			assertThat(row.get("aggregate_id")).isEqualTo(fixture.revisionId());
			assertThat(row.get("company_id")).isNull();
			assertThat(row.get("requested_by_user_id")).isNull();
			assertThat(row.get("source_notice_version_no")).isEqualTo(1L);
			assertThat(row.get("delivery_status")).isEqualTo("QUEUED");
			assertThat(row.get("attempt_count")).isEqualTo(0);
			assertThat(((Timestamp) row.get("occurred_at")).toInstant()).isEqualTo(T);
			ReanalysisRequest payload = jsonMapper.readValue(row.get("payload_json").toString(),
				ReanalysisRequest.class);
			assertThat(payload.dispatchRequestId()).isEqualTo(row.get("id"));
			assertThat(payload.companyId()).isNull();
			assertThat(payload.dataBasis()).isEqualTo(row.get("data_basis"));
			assertThat(payload.trigger()).isEqualTo("NOTICE_VERSION_CREATED");
			assertThat(payload.changeType()).isEqualTo("ADDED");
			assertThat(payload.changedResource().id()).isEqualTo(fixture.revisionId().toString());
			assertThat(payload.changedResource().version()).isEqualTo(1L);
			assertThat(payload.sourceVersions().noticeVersionId()).isEqualTo(fixture.revisionId());
			assertThat(payload.sourceVersions().noticeVersionNo()).isEqualTo(1L);
			assertThat(payload.sourceVersions().companyProfileVersion()).isNull();
			assertThat(payload.affectedNoticeIds()).containsExactly(fixture.opportunityId());
			assertThat(payload.requestedAt()).isEqualTo(T);
		}
	}

	@Test
	void 같은_버전을_다시_기록하면_새_행_없이_기존_두_행의_id를_돌려준다() {
		Fixture fixture = fixture(2);
		Recorded first = transactionTemplate.execute(status -> writer.recordVersionCreated(fixture.event()));
		List<Map<String, Object>> before = rows(fixture.opportunityId());

		// 다른 시각으로 다시 기록해도 최초 행의 본문·시각이 보존된다
		Recorded again = transactionTemplate.execute(status -> writer.recordVersionCreated(
			new VersionCreated(fixture.opportunityId(), fixture.revisionId(), fixture.revisionNo(), T.plusSeconds(3600))));

		assertThat(again.created()).isFalse();
		assertThat(again.registered()).isTrue();
		assertThat(again.publicOnlyDispatchId()).isEqualTo(first.publicOnlyDispatchId());
		assertThat(again.companySharedDispatchId()).isEqualTo(first.companySharedDispatchId());
		List<Map<String, Object>> after = rows(fixture.opportunityId());
		assertThat(after).hasSize(2);
		for (int i = 0; i < 2; i++) {
			assertThat(after.get(i).get("payload_json").toString()).isEqualTo(before.get(i).get("payload_json").toString());
			assertThat(after.get(i).get("occurred_at")).isEqualTo(before.get(i).get("occurred_at"));
			assertThat(((Timestamp) after.get(i).get("occurred_at")).toInstant()).isEqualTo(T);
		}
	}

	@Test
	void 트랜잭션_밖에서는_기록을_거절한다() {
		Fixture fixture = fixture(3);

		assertThatThrownBy(() -> writer.recordVersionCreated(fixture.event())).isInstanceOf(IllegalStateException.class);
		assertThat(rows(fixture.opportunityId())).isEmpty();
	}

	@Test
	void 버전_커밋이_롤백되면_outbox_행도_남지_않는다() {
		Fixture fixture = fixture(4);

		assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
			writer.recordVersionCreated(fixture.event());
			throw new IllegalStateException("버전 적재 실패");
		})).isInstanceOf(IllegalStateException.class);

		assertThat(rows(fixture.opportunityId())).isEmpty();
	}

	private List<Map<String, Object>> rows(UUID opportunityId) {
		return jdbc.queryForList("SELECT * FROM notice_outbox_events WHERE opportunity_id = ? ORDER BY data_basis",
			opportunityId);
	}

	// 003 값은 테이블 제약(NOT NULL·CHECK)만 만족하는 테스트 전용 값이다
	private Fixture fixture(long revisionNo) {
		UUID opportunityId = IdGenerator.newId();
		String noticeNo = "R26OBX" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunityId, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		UUID revisionId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json, input_components_json,
			    quality_state_json, overall_status, current_transition_seq, history_completeness, revision_status)
			VALUES (?, ?, ?, '000', '테스트 공고', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb, '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"RUNNING","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", revisionId, opportunityId, revisionNo, "test-input-" + revisionId, "test-canonical-" + revisionId);
		return new Fixture(opportunityId, revisionId, revisionNo);
	}

	private record Fixture(UUID opportunityId, UUID revisionId, long revisionNo) {

		VersionCreated event() {
			return new VersionCreated(opportunityId, revisionId, revisionNo, T);
		}
	}
}
