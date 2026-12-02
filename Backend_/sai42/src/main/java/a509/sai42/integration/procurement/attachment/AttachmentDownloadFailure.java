package a509.sai42.integration.procurement.attachment;

/**
 * 첨부 다운로드 실패 사유. {@code retryable}은 같은 URL을 나중에 다시 받아 볼 의미가 있는지다.
 * 006 {@code download_status}(URL_INVALID·FAILED) 매핑과 재시도 횟수는 이 값을 받는 저장 서비스가 정한다.
 */
public enum AttachmentDownloadFailure {

	INVALID_URL(false),
	/**
	 * 원천에 첨부 파일명은 있으나 URL이 비어 있다(다운로드 시도 안 함). URL 형식 오류(INVALID_URL)와 구분해 원인을 남긴다.
	 * 첨부 관측 자체는 보존한다(BE3 회신 2026-11-02: "파일명은 있지만 URL 없음 = 실제 첨부 관측으로 보존, 다운로드 불가와 원인 기록").
	 */
	URL_MISSING(false),
	HOST_NOT_ALLOWED(false),
	TOO_MANY_REDIRECTS(false),
	NOT_FOUND(false),
	/** 401·403: 원천이 접근을 막았다(로그인·권한 필요). 파일 없음(NOT_FOUND)·기타 4xx(CLIENT_ERROR)와 구분한다(NTC-004). */
	ACCESS_DENIED(false),
	CLIENT_ERROR(false),
	TOO_LARGE(false),
	EMPTY_BODY(false),
	RATE_LIMITED(true),
	SERVER_ERROR(true),
	TIMEOUT(true),
	IO_ERROR(true);

	private final boolean retryable;

	AttachmentDownloadFailure(boolean retryable) {
		this.retryable = retryable;
	}

	public boolean retryable() {
		return retryable;
	}
}
