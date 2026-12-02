package a509.sai42.notice.flow;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.notice.basic.NoticeBasicDataWriter;
import a509.sai42.notice.basic.NoticeBasicDataWriter.Outcome;
import a509.sai42.notice.flow.NoticeStorageFlowFixture.FlowResult;
import a509.sai42.notice.version.NoticeRevisionWriter;
import a509.sai42.notice.version.OpportunityRegistry;
import a509.sai42.notice.version.OpportunityRegistry.RegistrationOutcome;
import a509.sai42.support.IntegrationTest;

/**
 * 공고 1건 저장 컴포넌트 연결을 실제 DB로 검증한다(수집기 자동 연결 검증이 아님, 003 해시·canonical 값은 테스트 전용).
 *
 * <p>각 컴포넌트의 세부 규칙은 기존 테스트가 맡는다: 취소 판정 {@code NoticeCancellationJudgeTest}, 등록
 * {@code OpportunityRegistryTest}, 003·015 생성·동시 수집 멱등 {@code NoticeRevisionIdempotencyTest}, 기관·금액 값·원천 위치
 * {@code NoticeBasicDataWriterTest}. 여기서는 단계 사이의 연결(같은 공고·같은 버전·같은 트랜잭션)과 재실행 중복만 본다.</p>
 */
@IntegrationTest
class NoticeStorageFlowTest {

	@Autowired
	OpportunityRegistry registry;

	@Autowired
	NoticeRevisionWriter revisions;

	@Autowired
	NoticeBasicDataWriter basicData;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 정상_공고_1건은_002_003_DRAFT_015_seq1_기관_금액이_같은_공고_같은_버전에_연결되어_저장된다() throws Exception {
		ServiceNoticeItem item = NoticeStorageFlowFixture.fixtureItem();
		UUID apiCallId = NoticeStorageFlowFixture.apiCall(jdbc);

		FlowResult result = tx.execute(status -> NoticeStorageFlowFixture.run(registry, revisions, basicData, item,
			apiCallId, 0));

		RegistrationOutcome.Registered registered = (RegistrationOutcome.Registered) result.registration();
		UUID opportunityId = registered.registration().id();
		assertThat(registered.registration().created()).isTrue();
		assertThat(result.draft().created()).isTrue();
		assertThat(result.draft().revisionNo()).isEqualTo(1L);
		assertThat(result.basicData().items()).extracting(NoticeBasicDataWriter.ItemResult::outcome)
			.containsOnly(Outcome.STORED);

		Map<String, Object> opportunity = jdbc.queryForMap(
			"SELECT notice_no, record_status FROM opportunity WHERE id = ?", opportunityId);
		assertThat(opportunity.get("notice_no")).isEqualTo(item.bidNtceNo());
		assertThat(opportunity.get("record_status")).isEqualTo("ACTIVE");
		Map<String, Object> revision = jdbc.queryForMap("""
			SELECT opportunity_id, revision_status, source_notice_order, overall_status, current_transition_seq,
			       quality_state_json->>'collection_status' AS collection_status
			FROM opportunity_revision WHERE id = ?
			""", result.draft().revisionId());
		assertThat(revision.get("opportunity_id")).isEqualTo(opportunityId);
		assertThat(revision.get("revision_status")).isEqualTo("DRAFT");
		assertThat(revision.get("source_notice_order")).isEqualTo(item.bidNtceOrd());
		assertThat(revision.get("collection_status")).isEqualTo("RUNNING");
		assertThat(revision.get("current_transition_seq")).isEqualTo(1L);
		assertThat(jdbc.queryForObject("""
			SELECT transition_seq FROM processing_run WHERE opportunity_revision_id = ?
			""", Long.class, result.draft().revisionId())).isEqualTo(1L);
		// 기관 2역할·금액 3종이 이 버전 아래에 있다(값·원천 위치는 NoticeBasicDataWriterTest가 검증)
		assertThat(childCount("notice_organization", result.draft().revisionId())).isEqualTo(2);
		assertThat(childCount("notice_amount", result.draft().revisionId())).isEqualTo(3);
		assertCounts(opportunityId, 1, 1, 2, 3);
		assertThat(outboxCount(opportunityId)).as("DRAFT 단계 139 없음").isZero();
	}

	@Test
	void 같은_입력을_다시_실행하면_002_003_015_기관_금액이_늘지_않고_기존_행을_돌려준다() throws Exception {
		ServiceNoticeItem item = NoticeStorageFlowFixture.fixtureItem();
		UUID apiCallId = NoticeStorageFlowFixture.apiCall(jdbc);
		FlowResult first = tx.execute(status -> NoticeStorageFlowFixture.run(registry, revisions, basicData, item,
			apiCallId, 0));

		FlowResult again = tx.execute(status -> NoticeStorageFlowFixture.run(registry, revisions, basicData, item,
			apiCallId, 0));

		RegistrationOutcome.Registered registered = (RegistrationOutcome.Registered) again.registration();
		assertThat(registered.registration().created()).isFalse();
		assertThat(again.draft().created()).isFalse();
		assertThat(again.draft().revisionId()).isEqualTo(first.draft().revisionId());
		assertThat(again.basicData().items()).extracting(NoticeBasicDataWriter.ItemResult::outcome)
			.containsOnly(Outcome.ALREADY_STORED);
		assertCounts(registered.registration().id(), 1, 1, 2, 3);
	}

	private int childCount(String table, UUID revisionId) {
		return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE opportunity_revision_id = ?",
			Integer.class, revisionId);
	}

	private int outboxCount(UUID opportunityId) {
		return jdbc.queryForObject("SELECT count(*) FROM notice_outbox_events WHERE opportunity_id = ?", Integer.class,
			opportunityId);
	}

	static void assertCounts(JdbcTemplate jdbc, String noticeNo, int opportunities, int revisions, int transitions,
		int organizations, int amounts) {
		assertThat(jdbc.queryForObject("SELECT count(*) FROM opportunity WHERE notice_no = ?", Integer.class, noticeNo))
			.as("002").isEqualTo(opportunities);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM opportunity_revision v JOIN opportunity o ON o.id = v.opportunity_id WHERE o.notice_no = ?
			""", Integer.class, noticeNo)).as("003").isEqualTo(revisions);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM processing_run r JOIN opportunity_revision v ON v.id = r.opportunity_revision_id
			JOIN opportunity o ON o.id = v.opportunity_id WHERE o.notice_no = ?
			""", Integer.class, noticeNo)).as("015").isEqualTo(transitions);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM notice_organization n JOIN opportunity_revision v ON v.id = n.opportunity_revision_id
			JOIN opportunity o ON o.id = v.opportunity_id WHERE o.notice_no = ?
			""", Integer.class, noticeNo)).as("024").isEqualTo(organizations);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM notice_amount n JOIN opportunity_revision v ON v.id = n.opportunity_revision_id
			JOIN opportunity o ON o.id = v.opportunity_id WHERE o.notice_no = ?
			""", Integer.class, noticeNo)).as("025").isEqualTo(amounts);
	}

	private void assertCounts(UUID opportunityId, int revisions, int transitions, int organizations, int amounts) {
		String noticeNo = jdbc.queryForObject("SELECT notice_no FROM opportunity WHERE id = ?", String.class,
			opportunityId);
		assertCounts(jdbc, noticeNo, 1, revisions, transitions, organizations, amounts);
	}
}
