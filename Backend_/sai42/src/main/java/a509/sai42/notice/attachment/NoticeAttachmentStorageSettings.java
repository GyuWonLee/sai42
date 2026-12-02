package a509.sai42.notice.attachment;

import java.time.Duration;
import java.util.Objects;

/**
 * 공고 첨부 저장·정리 설정. <b>모든 값에 기본값이 없다.</b> 운영 값은 합의 후 설정으로 넣는다.
 *
 * <ul>
 *   <li>{@code retentionClass}: 007 {@code retention_class}(NOT NULL). 근거 명세가 없어 BE2 값이 미확정이다.</li>
 *   <li>{@code abandonAfter}: 예약(UPLOAD_PENDING) 후 이 시간이 지나면 정리 대상. BE1 076은 30분을 쓴다(2026-11-02 회신).
 *       BE2 값은 실제 다운로드·업로드 소요 시간과 재시도 정책을 확인한 뒤 정한다(2026-11-03, 미정. 제한 시간보다 충분히 길게).</li>
 *   <li>{@code deletionRetryAfter}: DELETE_PENDING(서버 중단 등으로 멈춤)·DELETE_FAILED 행을 다시 처리하기까지 기다리는 시간.
 *       BE2 값 미정.</li>
 *   <li>{@code abandonedDeletionReason}: 버려진 예약을 지울 때 007 {@code deletion_reason}(자유 text)에 남길 값.
 *       BE1과 같은 {@link #UPLOAD_ABANDONED}로 맞춘다(2026-11-03 합의). DELETED→DELETE_FAILED 되돌림은 이 사유의 행에만 허용된다.
 *       사유 사전은 만들지 않는다.</li>
 *   <li>{@code batchSize}: 한 번에 처리할 행 수.</li>
 * </ul>
 */
public record NoticeAttachmentStorageSettings(String retentionClass, Duration abandonAfter,
											  Duration deletionRetryAfter, String abandonedDeletionReason,
											  int batchSize) {

	/** 버려진 예약(UPLOAD_PENDING) 정리 사유. BE1 076과 같은 값(2026-11-03 합의). */
	public static final String UPLOAD_ABANDONED = "UPLOAD_ABANDONED";

	public NoticeAttachmentStorageSettings {
		requireText(retentionClass, "retentionClass");
		requireText(abandonedDeletionReason, "abandonedDeletionReason");
		requireNonNegative(abandonAfter, "abandonAfter");
		requireNonNegative(deletionRetryAfter, "deletionRetryAfter");
		if (batchSize <= 0) {
			throw new IllegalArgumentException("batchSize must be positive");
		}
	}

	private static void requireText(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(name + " is required");
		}
	}

	private static void requireNonNegative(Duration value, String name) {
		Objects.requireNonNull(value, name);
		if (value.isNegative()) {
			throw new IllegalArgumentException(name + " must not be negative");
		}
	}
}
