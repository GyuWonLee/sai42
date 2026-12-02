package a509.sai42.notice.collection;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.support.SimpleTriggerContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import a509.sai42.support.IntegrationTest;

/**
 * 정기 수집을 켠 설정으로 컨텍스트를 띄워, 실제로 등록된 cron 작업이 Asia/Seoul 기준 매일 03:00에 잡히는지 확인한다.
 * 서비스키가 없으므로 cron 시각이 와도 외부 호출은 없다. 예약 작업이 켜진 컨텍스트라 클래스가 끝나면 닫는다.
 */
@IntegrationTest
@TestPropertySource(properties = {
	"integration.procurement.bid-notice.collection.enabled=true",
	"sai42.scheduling.enabled=true"
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NoticeCollectionSchedulerTest {

	private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

	@Autowired
	ScheduledAnnotationBeanPostProcessor scheduledTasks;

	@Autowired
	NoticeCollectionScheduler scheduler;

	@Test
	void 정기_수집_cron_작업이_한국시간_매일_03시로_등록된다() {
		CronTask task = scheduledTasks.getScheduledTasks().stream().map(ScheduledTask::getTask)
			.filter(CronTask.class::isInstance).map(CronTask.class::cast)
			.filter(cron -> "0 0 3 * * *".equals(cron.getExpression())).findFirst().orElseThrow();

		SimpleTriggerContext context = new SimpleTriggerContext();
		Instant lastRun = ZonedDateTime.of(2026, 11, 3, 20, 0, 0, 0, SEOUL).toInstant();
		context.update(lastRun, lastRun, lastRun);
		Instant next = task.getTrigger().nextExecution(context);
		context.update(next, next, next);
		Instant after = task.getTrigger().nextExecution(context);

		assertThat(next).isEqualTo(ZonedDateTime.of(2026, 11, 4, 3, 0, 0, 0, SEOUL).toInstant());
		assertThat(after).isEqualTo(ZonedDateTime.of(2026, 11, 5, 3, 0, 0, 0, SEOUL).toInstant());
	}
}
