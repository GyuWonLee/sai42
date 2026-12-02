package a509.sai42.integration.procurement.attachment;

import java.util.Objects;

/**
 * 다운로드 실패를 006 {@code download_status}로 옮길지 정한다.
 *
 * <p><b>BE2 결정·BE3 확인(2026-11-04, DB-02 판단표 13장)</b>: FAILED = 재시도 소진, URL_INVALID = 확정된 재시도 불가 오류.
 * 단순 실패를 곧바로 둘 중 하나로 바꾸지 않는다.</p>
 *
 * <ul>
 *   <li>INVALID_URL(URL 형식 오류) → URL_INVALID(확정 비재시도). 다른 사유는 URL_INVALID로 일반화하지 않는다.</li>
 *   <li>그 밖의 모든 사유(재시도 가능 여부와 무관: TIMEOUT·IO_ERROR·NOT_FOUND·CLIENT_ERROR·TOO_LARGE·EMPTY_BODY·URL_MISSING 등)
 *       → 다운로드 처리 시도 횟수가 한도에 닿으면 FAILED, 아니면 RETRY(006 PENDING 유지). 404 같은 사유는 몇 번 더 시도하지만 횟수에
 *       상한이 있어 끝 상태에 반드시 도달한다.</li>
 * </ul>
 *
 * <p>한도 값과 횟수 기록은 {@code NoticeAttachmentRetrySettings}·006 {@code download_attempt_count}(V202611051810_02)가 맡는다.
 * 이 클래스는 한도 도달 여부만 받는다.</p>
 */
public final class AttachmentDownloadStatusPolicy {

	private AttachmentDownloadStatusPolicy() {
	}

	/**
	 * @param retryLimitReached 이번 시도로 다운로드 처리 시도 횟수가 한도에 도달했는지
	 */
	public static Decision decide(AttachmentDownloadOutcome.Failed failure, boolean retryLimitReached) {
		Objects.requireNonNull(failure, "failure");
		if (failure.reason() == AttachmentDownloadFailure.INVALID_URL) {
			return Decision.URL_INVALID;
		}
		return retryLimitReached ? Decision.FAILED : Decision.RETRY;
	}

	public enum Decision {

		/** 006을 URL_INVALID로 바꾼다 */
		URL_INVALID,

		/** 006을 FAILED로 바꾼다 */
		FAILED,

		/** 006은 PENDING 그대로 두고 다시 시도한다 */
		RETRY
	}
}
