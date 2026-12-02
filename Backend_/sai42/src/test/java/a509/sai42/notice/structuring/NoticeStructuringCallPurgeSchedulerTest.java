package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

/** 159 본문 정리 주기 작업: 30일 전 기준으로 DB 함수를 부르고, 실패해도 다음 날 다시 돈다. */
class NoticeStructuringCallPurgeSchedulerTest {

	private static final Instant NOW = Instant.parse("2026-12-15T18:40:00Z");

	@Test
	void 지금부터_30일_전에_끝난_시도의_본문만_정리하도록_부른다() {
		NoticeStructuringCallStore calls = mock(NoticeStructuringCallStore.class);
		when(calls.purgeBodies(any())).thenReturn(3);
		var scheduler = new NoticeStructuringCallPurgeScheduler(calls, Clock.fixed(NOW, ZoneOffset.UTC));

		assertThat(scheduler.purge()).isEqualTo(3);
		verify(calls).purgeBodies(Instant.parse("2026-11-15T18:40:00Z"));
	}

	@Test
	void 정리가_실패해도_예외를_밖으로_던지지_않는다() {
		NoticeStructuringCallStore calls = mock(NoticeStructuringCallStore.class);
		when(calls.purgeBodies(any())).thenThrow(new IllegalStateException("권한 없음"));
		var scheduler = new NoticeStructuringCallPurgeScheduler(calls, Clock.fixed(NOW, ZoneOffset.UTC));

		assertThat(scheduler.purge()).isZero();
	}
}
