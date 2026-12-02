package a509.sai42.notice.collection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

import a509.sai42.notice.collection.NoticeCollectionService.CollectionWindow;

/**
 * 정기 수집 설정(기본 cron·시간대)과 조회 범위 고정 규칙. Spring 컨텍스트 없이 검증한다.
 */
class NoticeCollectionScheduleTest {

	private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

	@Test
	void 기본_cron은_매일_한국시간_03시이고_UTC로는_전날_18시다() {
		NoticeCollectionProperties properties = new NoticeCollectionProperties(false, null, null, null, null, 0, 0,
			null, 0, null);
		CronExpression cron = CronExpression.parse(properties.cron());
		ZonedDateTime evening = ZonedDateTime.of(2026, 11, 3, 20, 0, 0, 0, properties.zoneId());

		ZonedDateTime next = cron.next(evening);
		ZonedDateTime after = cron.next(next);

		assertThat(properties.zoneId()).isEqualTo(SEOUL);
		assertThat(next).isEqualTo(ZonedDateTime.of(2026, 11, 4, 3, 0, 0, 0, SEOUL));
		assertThat(next.toInstant()).isEqualTo(Instant.parse("2026-11-03T18:00:00Z"));
		assertThat(after).isEqualTo(ZonedDateTime.of(2026, 11, 5, 3, 0, 0, 0, SEOUL));
		assertThat(Duration.between(next, after)).isEqualTo(Duration.ofDays(1));
	}

	@Test
	void 스케줄_메서드는_설정의_cron과_zone을_그대로_쓴다() throws NoSuchMethodException {
		Method method = NoticeCollectionScheduler.class.getMethod("collectDaily");
		Scheduled scheduled = method.getAnnotation(Scheduled.class);

		assertThat(scheduled.cron()).isEqualTo("${integration.procurement.bid-notice.collection.cron}");
		assertThat(scheduled.zone()).isEqualTo("${integration.procurement.bid-notice.collection.zone}");
		assertThat(scheduled.fixedDelay()).isEqualTo(-1);
		assertThat(scheduled.fixedRate()).isEqualTo(-1);
		assertThat(scheduled.initialDelay()).isEqualTo(-1);
	}

	@Test
	void 잘못된_cron이나_시간대는_기동_때_거절한다() {
		assertThatThrownBy(() -> new NoticeCollectionProperties(false, "매일 3시", null, null, null, 0, 0, null, 0, null))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new NoticeCollectionProperties(false, null, "Asia/Nowhere", null, null, 0, 0, null, 0, null))
			.isInstanceOf(java.time.DateTimeException.class);
	}

	@Test
	void 조회_범위는_실행_시점_직전_24시간을_분_단위로_고정하고_같은_분이면_같은_멱등_키다() {
		Instant run = Instant.parse("2026-11-03T18:00:27.123Z");

		CollectionWindow window = CollectionWindow.endingAt(run, Duration.ofHours(24));
		CollectionWindow sameMinute = CollectionWindow.endingAt(run.plusSeconds(20), Duration.ofHours(24));
		CollectionWindow nextMinute = CollectionWindow.endingAt(run.plusSeconds(60), Duration.ofHours(24));

		assertThat(window.inquiryTo()).isEqualTo(Instant.parse("2026-11-03T18:00:00Z"));
		assertThat(window.inquiryFrom()).isEqualTo(Instant.parse("2026-11-02T18:00:00Z"));
		assertThat(window.idempotencyKey())
			.isEqualTo(NoticeCollectionService.KEY_PREFIX + "202611030300-202611040300");
		assertThat(window.idempotencyKey()).contains(NoticeCollectionService.POLICY_VERSION);
		assertThat(sameMinute.idempotencyKey()).isEqualTo(window.idempotencyKey());
		assertThat(nextMinute.idempotencyKey()).isNotEqualTo(window.idempotencyKey());
		assertThat(window.criteria().stopRule()).isEqualTo(NoticeCollectionCriteria.StopRule.DOCUMENTED_EMPTY_PAGE);
		assertThat(window.criteria().adapterVersion()).isEqualTo(NoticePageFetcher.ADAPTER_VERSION);
		assertThat(window.scope()).containsEntry("inquiry_from", "2026-11-02T18:00:00Z")
			.containsEntry("partition", NoticeCollectionService.PARTITION);
	}
}
