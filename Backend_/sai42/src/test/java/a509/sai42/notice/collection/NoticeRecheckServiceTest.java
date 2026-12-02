package a509.sai42.notice.collection;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.procurement.notice.BidNoticeApiClient;
import a509.sai42.integration.procurement.notice.dto.ServiceNoticeSearchRequest;
import a509.sai42.notice.collection.NoticeCollectionService.CollectionWindow;
import a509.sai42.support.IntegrationTest;

/** 공고번호 재확인 조회(NTC-001): 요청 파라미터, 작업 조건 저장, 대상 선정. */
@IntegrationTest
class NoticeRecheckServiceTest {

	private static final Instant NOW = Instant.parse("2026-11-07T03:00:00Z");

	@Autowired
	NoticeRecheckService service;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 공고번호_조회는_inqryDiv_2와_공고번호만_보내고_기간을_넣지_않는다() {
		Map<String, String> params = BidNoticeApiClient.requestParams(
			new ServiceNoticeSearchRequest(1, 100, NOW, NOW, "R26BK00000001"));

		assertThat(params).containsEntry("inqryDiv", "2").containsEntry("bidNtceNo", "R26BK00000001")
			.doesNotContainKeys("inqryBgnDt", "inqryEndDt");
		assertThat(BidNoticeApiClient.requestParams(new ServiceNoticeSearchRequest(1, 100, NOW.minusSeconds(60), NOW)))
			.containsEntry("inqryDiv", "1").doesNotContainKey("bidNtceNo");
	}

	@Test
	void 재확인_작업_조건은_공고번호를_저장하고_다시_읽으며_기간_수집과_정책이_다르다() {
		CollectionWindow window = CollectionWindow.recheck("R26BK00000002", NOW);
		NoticeCollectionCriteria criteria = window.criteria();

		assertThat(criteria.noticeNo()).isEqualTo("R26BK00000002");
		assertThat(criteria.policyVersion()).isEqualTo(NoticeCollectionService.RECHECK_POLICY_VERSION);
		assertThat(criteria.partition()).isEqualTo("recheck:R26BK00000002");
		assertThat(NoticeCollectionCriteria.fromJson(criteria.toJson())).isEqualTo(criteria);
		assertThat(window.idempotencyKey()).isEqualTo(CollectionWindow.recheck("R26BK00000002", NOW.plusSeconds(30))
			.idempotencyKey());
		NoticeCollectionCriteria period = CollectionWindow.between(NOW.minusSeconds(3600), NOW).criteria();
		assertThat(period.noticeNo()).isNull();
		assertThat(period.toJson()).doesNotContainKey("notice_no");
		assertThat(NoticeCollectionCriteria.fromJson(period.toJson())).isEqualTo(period);
	}

	@Test
	void 대상은_마감_전이거나_미확정인_공개된_공고_중_오래_안_본_것이다() {
		String open = notice(NOW.minus(Duration.ofDays(2)), "ACTIVE", NOW.plus(Duration.ofDays(3)), true);
		String unknownDeadline = notice(NOW.minus(Duration.ofDays(3)), "ACTIVE", null, true);
		String closed = notice(NOW.minus(Duration.ofDays(2)), "ACTIVE", NOW.minus(Duration.ofDays(1)), true);
		String recent = notice(NOW.minus(Duration.ofHours(1)), "ACTIVE", NOW.plus(Duration.ofDays(3)), true);
		String cancelled = notice(NOW.minus(Duration.ofDays(2)), "CANCELLED", null, true);
		String draftOnly = notice(NOW.minus(Duration.ofDays(2)), "ACTIVE", null, false);

		assertThat(service.candidates(NOW, Duration.ofHours(12), 10_000))
			.contains(unknownDeadline, open).doesNotContain(closed, recent, cancelled, draftOnly);
		assertThat(service.candidates(NOW, Duration.ofHours(12), 10_000).indexOf(unknownDeadline))
			.isLessThan(service.candidates(NOW, Duration.ofHours(12), 10_000).indexOf(open));
	}

	private String notice(Instant lastSeen, String recordStatus, Instant deadline, boolean finalized) {
		UUID id = IdGenerator.newId();
		String noticeNo = "R26RC" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, ?, 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, noticeNo, Timestamp.from(lastSeen), Timestamp.from(lastSeen), recordStatus, noticeNo);
		UUID revision = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '재확인 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?)
			""", revision, id, "in-" + revision, "cn-" + revision, finalized ? "FINALIZED" : "DRAFT",
			finalized ? Timestamp.from(lastSeen) : null);
		if (deadline != null) {
			jdbc.update("""
				INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
				    ends_at, timezone_name, is_required, requirement_policy_version, source_field, canonical_path,
				    schedule_raw, interpretation_status)
				VALUES (?, ?, 'schedule/BID_CLOSE', 'bidClseDt', 'APPLICATION', ?, 'Asia/Seoul', true, 'notice-deadline/v1',
				        '/bidClseDt', '/schedule/BID_CLOSE', '202611101000', 'SUCCEEDED')
				""", IdGenerator.newId(), revision, Timestamp.from(deadline));
		}
		return noticeNo;
	}
}
