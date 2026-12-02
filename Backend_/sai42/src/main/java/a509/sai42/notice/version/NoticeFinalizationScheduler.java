package a509.sai42.notice.version;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 공고 버전 최종화 주기 실행. {@code sai42.notice.finalization.enabled=true}일 때만 빈이 만들어진다(기본 false).
 *
 * <p>실행이 끝난 뒤 {@code interval}만큼 쉬고 다시 돈다(fixed delay라 실행이 겹치지 않는다). 시작 직후에는 돌지 않고
 * {@code interval} 뒤 처음 돈다. {@code sai42.scheduling.enabled=false}(테스트)면 {@code @EnableScheduling}이 꺼져 돌지 않는다.</p>
 */
@Component
@ConditionalOnProperty(prefix = "sai42.notice.finalization", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(NoticeFinalizationProperties.class)
public class NoticeFinalizationScheduler {

	private final NoticeFinalizationRunner runner;
	private final NoticeFinalizationProperties properties;

	public NoticeFinalizationScheduler(NoticeFinalizationRunner runner, NoticeFinalizationProperties properties) {
		this.runner = runner;
		this.properties = properties;
	}

	@Scheduled(fixedDelayString = "${sai42.notice.finalization.interval:10m}",
		initialDelayString = "${sai42.notice.finalization.interval:10m}")
	public void run() {
		runner.runOnce(properties.batchSize(), properties.maxPerRun());
	}
}
