package a509.sai42.notice.version;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 공고 버전 최종화 주기 실행 설정({@code sai42.notice.finalization}).
 *
 * <p>운영값은 BE3 DB-02 확정 범위 정리 뒤 정한다. 그전까지 {@code enabled}는 false이고 스케줄 빈이 없다.</p>
 *
 * @param enabled   주기 실행 등록 여부. 기본 false
 * @param interval  한 번 실행이 끝난 뒤 다음 실행까지 간격(fixed delay). 기본 10분
 * @param batchSize 후보 한 페이지 크기. 기본 100
 * @param maxPerRun 한 번 실행에서 검사할 최대 후보 수. 넘으면 다음 실행이 처음부터 다시 본다. 기본 1000
 */
@ConfigurationProperties(prefix = "sai42.notice.finalization")
public record NoticeFinalizationProperties(boolean enabled, Duration interval, int batchSize, int maxPerRun) {

	public NoticeFinalizationProperties {
		interval = interval == null ? Duration.ofMinutes(10) : interval;
		batchSize = batchSize <= 0 ? 100 : batchSize;
		maxPerRun = maxPerRun <= 0 ? 1_000 : maxPerRun;
		if (interval.isNegative() || interval.isZero()) {
			throw new IllegalArgumentException("sai42.notice.finalization.interval은 0보다 커야 합니다.");
		}
		if (maxPerRun < batchSize) {
			throw new IllegalArgumentException("sai42.notice.finalization.max-per-run은 batch-size 이상이어야 합니다.");
		}
	}
}
