package a509.sai42.notice.collection;

import java.time.Duration;
import java.time.ZoneId;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.scheduling.support.CronExpression;

/**
 * 공고 정기 수집 설정({@code integration.procurement.bid-notice.collection}).
 *
 * <p>{@code enabled}·{@code cron}·{@code zone}은 application.yml의 정기 수집 정책이며 {@link NoticeCollectionScheduler}가 소비한다.
 * 나머지는 실행기({@link NoticeCollectionService}) 운영값이다. 공고 수집의 운영값은 실측 전이라 기본값은 임시다.</p>
 *
 * @param enabled     정기 수집 스케줄 등록 여부. 기본 false(테스트·서비스키 없는 환경)
 * @param cron        Spring cron(6필드). 기본 매일 03:00
 * @param zone        cron 기준 시간대. 기본 Asia/Seoul
 * @param window      실행 시점 직전 조회 기간. 기본 24시간(초기 정책). 분 단위 경계 중복은 002 UNIQUE·ON CONFLICT로 흡수
 * @param maxBackfill 정기 수집이 이전 관측 범위 끝부터 이어 받을 때의 최대 보충 기간. 기본 7일. 서버 중단·최종 실패로 생긴 공백을
 *                    이 기간 안에서 자동으로 메우고, 더 오래된 범위는 수동 재수집({@code collect(window)}) 대상
 * @param pageSize    목록 조회 {@code numOfRows}. 공식 상한 미확인(임시 100)
 * @param maxPages    작업당 페이지 상한. 넘으면 PAGE_LIMIT_EXCEEDED로 실패 기록(완료로 표시하지 않음)
 * @param lease       작업 점유 유지 시간. 페이지마다 연장한다
 * @param maxAttempts 작업당 최대 시도 수
 * @param retryDelay  재시도 가능 실패 뒤 다음 선점까지 대기
 */
@ConfigurationProperties(prefix = "integration.procurement.bid-notice.collection")
public record NoticeCollectionProperties(boolean enabled, String cron, String zone, Duration window,
										 Duration maxBackfill, int pageSize, int maxPages, Duration lease, int maxAttempts,
										 Duration retryDelay) {

	public static final String DEFAULT_CRON = "0 0 3 * * *";
	public static final String DEFAULT_ZONE = "Asia/Seoul";

	public NoticeCollectionProperties {
		cron = cron == null || cron.isBlank() ? DEFAULT_CRON : cron;
		zone = zone == null || zone.isBlank() ? DEFAULT_ZONE : zone;
		window = window == null ? Duration.ofHours(24) : window;
		maxBackfill = maxBackfill == null ? Duration.ofDays(7) : maxBackfill;
		pageSize = pageSize <= 0 ? 100 : pageSize;
		maxPages = maxPages <= 0 ? 1_000 : maxPages;
		lease = lease == null ? Duration.ofMinutes(10) : lease;
		maxAttempts = maxAttempts <= 0 ? 3 : maxAttempts;
		retryDelay = retryDelay == null ? Duration.ofMinutes(10) : retryDelay;
		if (!CronExpression.isValidExpression(cron)) {
			throw new IllegalArgumentException("integration.procurement.bid-notice.collection.cron이 올바르지 않습니다: " + cron);
		}
		ZoneId.of(zone);
		if (window.isNegative() || window.isZero()) {
			throw new IllegalArgumentException("integration.procurement.bid-notice.collection.window는 0보다 커야 합니다.");
		}
		if (maxBackfill.compareTo(window) < 0) {
			throw new IllegalArgumentException("integration.procurement.bid-notice.collection.max-backfill은 window 이상이어야 합니다.");
		}
		if (lease.isNegative() || lease.isZero() || retryDelay.isNegative() || retryDelay.isZero()) {
			throw new IllegalArgumentException("integration.procurement.bid-notice.collection.lease·retry-delay는 0보다 커야 합니다.");
		}
	}

	public ZoneId zoneId() {
		return ZoneId.of(zone);
	}
}
