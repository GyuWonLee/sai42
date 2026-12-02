package a509.sai42.company.document;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 기업 문서 PDF 변환 작업 설정(157). 기본값은 application.yml(sai42.document.preview.company), 작업 주기는 같은 곳의 interval.
 * 변환기 자체 설정(경로·시간 상한·크기 상한)은 공용 부품 설정(sai42.document.preview)이다.
 *
 * @param lease        선점 시간. 변환 상한 + 원본 내려받기·PDF 올리기가 끝날 만큼
 * @param maxAttempts  다시 하면 될 수 있는 실패(RETRYABLE)의 총 시도 수(첫 시도 포함)
 * @param retryBackoff n번째 실패 뒤 기다리는 시간(목록보다 많이 실패하면 마지막 값)
 * @param busyRetry    다른 변환이 자리를 쓰는 중(BUSY)이거나 선점 뒤 설정 오류(SETUP)일 때 기다리는 시간(횟수를 세지 않음).
 *                     설정 오류로 쉬는 동안은 부품이 ready()=false라 아예 선점하지 않는다
 * @param hwpxEnabled  HWP 원본 보기를 AI가 보관한 HWPX → 이 변환기로 만든다(기본 false = AI SDK PDF만)
 */
@ConfigurationProperties(prefix = "sai42.document.preview.company")
record DocumentPreviewProperties(Duration lease, int maxAttempts, List<Duration> retryBackoff, Duration busyRetry,
								 boolean hwpxEnabled) {

	/** attempts번 실패한 뒤 다시 하는 시각. */
	Instant retryAt(Instant now, int attempts) {
		return now.plus(retryBackoff.get(Math.min(Math.max(attempts, 1), retryBackoff.size()) - 1));
	}
}
