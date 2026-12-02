package a509.sai42.company.affiliation;

import org.springframework.http.HttpStatus;

import a509.sai42.common.exception.ErrorCode;

/**
 * 소속 확인 요청 오류 코드(API 명세 3.5, 4.2, 6.6).
 */
public enum AffiliationErrorCode implements ErrorCode {

	// 종료된 요청(APPROVED·REJECTED·WITHDRAWN·SUPERSEDED·EXPIRED)에 서류 제출·승인·반려·재제출 요청
	AFFILIATION_VERIFICATION_CLOSED(HttpStatus.CONFLICT, "이미 종료된 소속 확인 요청입니다."),
	// 종료된 요청 철회
	AFFILIATION_VERIFICATION_NOT_WITHDRAWABLE(HttpStatus.CONFLICT, "이미 종료되어 철회할 수 없는 소속 확인 요청입니다.");

	private final HttpStatus status;
	private final String message;

	AffiliationErrorCode(HttpStatus status, String message) {
		this.status = status;
		this.message = message;
	}

	@Override
	public HttpStatus status() {
		return status;
	}

	@Override
	public String code() {
		return name();
	}

	@Override
	public String message() {
		return message;
	}
}
