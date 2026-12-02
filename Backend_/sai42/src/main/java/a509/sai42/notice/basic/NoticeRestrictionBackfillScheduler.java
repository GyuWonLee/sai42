package a509.sai42.notice.basic;

import java.time.Duration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 확정 버전 제한 조건 채우기 주기 실행({@link NoticeRestrictionBackfillRunner}). {@code sai42.notice.restriction-backfill.enabled=true}일
 * 때만 빈이 만들어진다(기본 false). 시작 후 {@code interval} 뒤 처음 돌고, 실행이 끝난 뒤 {@code interval}마다 다시 돈다.
 * 대상이 없어지면 아무것도 하지 않으므로, 채운 뒤에는 스위치를 다시 끈다.
 */
@Component
@ConditionalOnProperty(prefix = "sai42.notice.restriction-backfill", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(NoticeRestrictionBackfillScheduler.Properties.class)
public class NoticeRestrictionBackfillScheduler {

	private final NoticeRestrictionBackfillRunner runner;
	private final Properties properties;

	public NoticeRestrictionBackfillScheduler(NoticeRestrictionBackfillRunner runner, Properties properties) {
		this.runner = runner;
		this.properties = properties;
	}

	@Scheduled(fixedDelayString = "${sai42.notice.restriction-backfill.interval:10m}",
		initialDelayString = "${sai42.notice.restriction-backfill.interval:10m}")
	public void run() {
		runner.runOnce(properties.batchSize(), properties.pageSize(), properties.maxPages());
	}

	/**
	 * @param enabled   주기 실행 등록 여부. 기본 false
	 * @param interval  실행 간격(fixed delay). 기본 10분
	 * @param batchSize 한 번 실행에서 채울 최대 버전 수. 기본 50
	 * @param pageSize  조건 조회 한 페이지 크기. 기본 100
	 * @param maxPages  조건 조회 최대 페이지. 기본 10
	 */
	@ConfigurationProperties(prefix = "sai42.notice.restriction-backfill")
	public record Properties(boolean enabled, Duration interval, int batchSize, int pageSize, int maxPages) {

		public Properties {
			interval = interval == null ? Duration.ofMinutes(10) : interval;
			batchSize = batchSize <= 0 ? 50 : batchSize;
			pageSize = pageSize <= 0 ? 100 : pageSize;
			maxPages = maxPages <= 0 ? 10 : maxPages;
			if (interval.isNegative() || interval.isZero()) {
				throw new IllegalArgumentException("sai42.notice.restriction-backfill.interval은 0보다 커야 합니다.");
			}
		}
	}
}
