package a509.sai42.notice.structuring;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 구조화 실행기 주기 실행({@link NoticeStructuringExecutor#runOnce}). {@code sai42.notice.structuring.executor.enabled=true}일 때만
 * 빈이 만들어진다(기본 false). 가운데 구간이 없으면 켜도 새 시도는 시작하지 않고 회수·채택 뒤 품질 처리만 한다.
 * 켜는 시점은 제한 개방 때 BE3 요청에 맞춘다(자동 승인 스위치와 따로).
 */
@Component
@ConditionalOnProperty(prefix = "sai42.notice.structuring.executor", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(NoticeStructuringExecutorScheduler.Properties.class)
public class NoticeStructuringExecutorScheduler {

	private static final Logger log = LoggerFactory.getLogger(NoticeStructuringExecutorScheduler.class);

	private final NoticeStructuringExecutor executor;
	private final Properties properties;

	public NoticeStructuringExecutorScheduler(NoticeStructuringExecutor executor, Properties properties) {
		this.executor = executor;
		this.properties = properties;
	}

	@Scheduled(fixedDelayString = "${sai42.notice.structuring.executor.interval:1m}",
		initialDelayString = "${sai42.notice.structuring.executor.interval:1m}")
	public void run() {
		NoticeStructuringExecutor.Summary summary = executor.runOnce(properties.batchSize());
		if (summary.reclaimed() + summary.orphaned() + summary.afterAdoption() + summary.started() > 0) {
			log.info("구조화 실행기: 임대 만료 회수 {}, 임대 없는 시도 정리 {}, 채택 뒤 처리 {}, 시도 {} {}", summary.reclaimed(),
				summary.orphaned(), summary.afterAdoption(), summary.started(), summary.results());
		}
	}

	/**
	 * @param enabled   주기 실행 등록 여부. 기본 false
	 * @param interval  실행 간격(fixed delay). 기본 1분
	 * @param batchSize 한 바퀴에서 다룰 최대 시도·회수·재처리 수. 기본 5
	 */
	@ConfigurationProperties(prefix = "sai42.notice.structuring.executor")
	public record Properties(boolean enabled, Duration interval, int batchSize) {

		public Properties {
			interval = interval == null ? Duration.ofMinutes(1) : interval;
			batchSize = batchSize <= 0 ? 5 : batchSize;
			if (interval.isNegative() || interval.isZero()) {
				throw new IllegalArgumentException("sai42.notice.structuring.executor.interval은 0보다 커야 합니다.");
			}
		}
	}
}
