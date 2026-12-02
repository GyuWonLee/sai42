package a509.sai42.notice.flow;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;
import a509.sai42.notice.basic.NoticeBasicDataWriter;
import a509.sai42.notice.version.NoticeRevisionWriter;
import a509.sai42.notice.version.OpportunityRegistry;
import a509.sai42.support.IntegrationTest;

/**
 * 공고 1건 저장 흐름에서 기관·금액 저장이 실패하면 같은 트랜잭션의 새 003 DRAFT·015 초기 기록(그리고 새 002)도 남지 않는지
 * 실제 DB로 검증한다. 저장 실패는 spy로 만든다(실패 원인 자체는 {@code NoticeBasicDataWriterTest}가 검증).
 */
@IntegrationTest
class NoticeStorageFlowRollbackTest {

	@MockitoSpyBean
	NoticeBasicDataWriter basicData;

	@Autowired
	OpportunityRegistry registry;

	@Autowired
	NoticeRevisionWriter revisions;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@AfterEach
	void tearDown() {
		reset(basicData);
	}

	// 저장기는 MANDATORY 트랜잭션 프록시라 스텁 설정 호출도 트랜잭션 안에서 한다
	private void failBasicDataWrites() {
		tx.executeWithoutResult(status ->
			doThrow(new IllegalStateException("기관·금액 저장 실패")).when(basicData).write(any(), any(), any()));
	}

	@Test
	void 기관_금액_저장이_실패하면_새_002_003_DRAFT_015_초기_기록이_모두_롤백되고_다시_실행하면_정상_저장된다() throws Exception {
		ServiceNoticeItem item = NoticeStorageFlowFixture.fixtureItem();
		UUID apiCallId = NoticeStorageFlowFixture.apiCall(jdbc);
		failBasicDataWrites();

		assertThatThrownBy(() -> tx.execute(status -> NoticeStorageFlowFixture.run(registry, revisions, basicData, item,
			apiCallId, 0))).isInstanceOf(IllegalStateException.class).hasMessageContaining("기관·금액 저장 실패");

		NoticeStorageFlowTest.assertCounts(jdbc, item.bidNtceNo(), 0, 0, 0, 0, 0);

		reset(basicData);
		tx.execute(status -> NoticeStorageFlowFixture.run(registry, revisions, basicData, item, apiCallId, 0));
		NoticeStorageFlowTest.assertCounts(jdbc, item.bidNtceNo(), 1, 1, 1, 2, 3);
	}

	@Test
	void 기존_공고의_새_입력에서_기관_금액_저장이_실패하면_새_DRAFT와_초기_기록만_롤백되고_기존_버전은_남는다() throws Exception {
		ServiceNoticeItem item = NoticeStorageFlowFixture.fixtureItem();
		UUID apiCallId = NoticeStorageFlowFixture.apiCall(jdbc);
		tx.execute(status -> NoticeStorageFlowFixture.run(registry, revisions, basicData, item, apiCallId, 0));
		ServiceNoticeItem nextOrder = NoticeStorageFlowFixture.withOrder(item, "001");
		failBasicDataWrites();

		assertThatThrownBy(() -> tx.execute(status -> NoticeStorageFlowFixture.run(registry, revisions, basicData,
			nextOrder, apiCallId, 0))).isInstanceOf(IllegalStateException.class);

		NoticeStorageFlowTest.assertCounts(jdbc, item.bidNtceNo(), 1, 1, 1, 2, 3);
	}
}
