package a509.sai42.notice.attachment;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 공고 첨부 다운로드·저장·정리 실행 설정({@code sai42.notice.attachment}).
 *
 * <p>{@code enabled=true}일 때만 바인딩된다({@link NoticeAttachmentRunConfig}). <b>운영값에는 기본값을 두지 않는다</b> —
 * {@code retention_class}(BE1 결정 대기)·정리 대기 시간·재시도 한도·간격은 합의 후 설정으로 넣고, 하나라도 비면 기동을 거절한다
 * (조용히 임시값으로 돌지 않게).</p>
 *
 * @param enabled            실행 연결 여부. 기본 false
 * @param retentionClass     007 retention_class. 필수
 * @param abandonAfter       예약(UPLOAD_PENDING) 후 정리 대상이 되기까지. 필수
 * @param deletionRetryAfter 삭제 대기·실패 행 재처리 대기. 필수
 * @param batchSize          한 번에 다운로드·정리할 행 수. 필수(양수)
 * @param maxAttempts        다운로드 처리 시도 한도. 필수(양수)
 * @param retryInterval      마지막 시도 후 다시 고를 때까지(점유 시간 역할). 필수(하루 이하)
 * @param tempDirectory      다운로드 임시 파일 디렉터리. 필수
 * @param downloadInterval   다운로드 실행 간격(fixed delay). 필수
 * @param cleanupInterval    버려진 예약 정리·삭제 재처리 간격(fixed delay). 필수
 */
@ConfigurationProperties(prefix = "sai42.notice.attachment")
public record NoticeAttachmentRunProperties(boolean enabled, String retentionClass, Duration abandonAfter,
											Duration deletionRetryAfter, int batchSize, int maxAttempts,
											Duration retryInterval, String tempDirectory, Duration downloadInterval,
											Duration cleanupInterval) {

	/** 값이 모두 있는지 확인하고 저장·정리 설정으로 바꾼다(빈 값이면 {@link IllegalArgumentException}). */
	public NoticeAttachmentStorageSettings storageSettings() {
		return new NoticeAttachmentStorageSettings(retentionClass, abandonAfter, deletionRetryAfter,
			NoticeAttachmentStorageSettings.UPLOAD_ABANDONED, batchSize);
	}

	public NoticeAttachmentRetrySettings retrySettings() {
		return new NoticeAttachmentRetrySettings(maxAttempts, retryInterval);
	}

	public Path tempPath() {
		if (tempDirectory == null || tempDirectory.isBlank()) {
			throw new IllegalArgumentException("sai42.notice.attachment.temp-directory is required");
		}
		return Path.of(tempDirectory);
	}

	/** 실행 간격 두 개가 있고 양수인지 확인한다. */
	public void requireIntervals() {
		requirePositive(downloadInterval, "download-interval");
		requirePositive(cleanupInterval, "cleanup-interval");
	}

	private static void requirePositive(Duration value, String name) {
		Objects.requireNonNull(value, "sai42.notice.attachment." + name + " is required");
		if (value.isNegative() || value.isZero()) {
			throw new IllegalArgumentException("sai42.notice.attachment." + name + " must be positive");
		}
	}
}
