package a509.sai42.notice.structuring;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 159 구조화 호출 기록의 요청·응답 본문 정리(보관 30일, BE3 확정). 매일 한 번 {@link NoticeStructuringCallStore#purgeBodies}를 부른다.
 * DB 함수가 시도가 끝났고(SUCCEEDED·FAILED·CANCELLED) 끝난 지 30일이 지났으며 그 시도의 R이 열려 있지 않은 호출만 비우고,
 * SHA·상태·사용량은 남긴다.
 *
 * <p>{@code sai42.notice.structuring.call-purge.enabled}가 true일 때만 빈이 만들어진다. 기본값은 실행기 스위치를 따른다
 * (본문은 실행기가 돌아야 생기므로). 실행기를 끈 뒤에도 남은 본문을 정리하려면 이 스위치만 켜 둔다.</p>
 */
@Component
@ConditionalOnProperty(prefix = "sai42.notice.structuring.call-purge", name = "enabled", havingValue = "true")
public class NoticeStructuringCallPurgeScheduler {

	/** 본문 보관 기간(BE3 11-10 확정). */
	static final Duration BODY_RETENTION = Duration.ofDays(30);

	private static final Logger log = LoggerFactory.getLogger(NoticeStructuringCallPurgeScheduler.class);

	private final NoticeStructuringCallStore calls;
	private final Clock clock;

	public NoticeStructuringCallPurgeScheduler(NoticeStructuringCallStore calls, Clock clock) {
		this.calls = calls;
		this.clock = clock;
	}

	@Scheduled(cron = "${sai42.notice.structuring.call-purge.cron:0 40 3 * * *}", zone = "Asia/Seoul")
	public void run() {
		purge();
	}

	/** @return 본문을 비운 호출 수 */
	int purge() {
		Instant before = clock.instant().minus(BODY_RETENTION);
		try {
			int purged = calls.purgeBodies(before);
			if (purged > 0) {
				log.info("구조화 호출 본문 정리: {}건(끝난 지 {}일 지난 시도)", purged, BODY_RETENTION.toDays());
			}
			return purged;
		} catch (RuntimeException e) {
			log.warn("구조화 호출 본문 정리 실패", e);
			return 0;
		}
	}
}
