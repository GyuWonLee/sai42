package a509.sai42.notice.attachment;

import java.time.Duration;
import java.util.Objects;

/**
 * 공고 첨부 원천 다운로드 재시도 설정. <b>기본값이 없다</b>(운영값 미정). 설정이 없으면 다운로드 처리를 만들 수 없다.
 *
 * @param maxAttempts   다운로드 처리 시도 최대 횟수(양수). 다운로드 처리 실패로 이 횟수에 닿으면 006을 FAILED로 바꾼다
 *                      (저장소 쪽 실패는 세지 않는다)
 * @param retryInterval 마지막 시도 후 다시 고를 때까지의 간격(양수, 하루 이하). 같은 행을 두 실행이 동시에 받지 않게 하는
 *                      점유 시간 역할도 하므로 다운로드 한 건의 최대 소요 시간보다 길어야 한다
 */
public record NoticeAttachmentRetrySettings(int maxAttempts, Duration retryInterval) {

	private static final Duration MAX_INTERVAL = Duration.ofDays(1);

	public NoticeAttachmentRetrySettings {
		if (maxAttempts <= 0) {
			throw new IllegalArgumentException("maxAttempts는 1 이상이어야 합니다.");
		}
		Objects.requireNonNull(retryInterval, "retryInterval");
		if (retryInterval.isNegative() || retryInterval.isZero() || retryInterval.compareTo(MAX_INTERVAL) > 0) {
			throw new IllegalArgumentException("retryInterval은 0보다 크고 하루 이하여야 합니다.");
		}
	}
}
