package a509.sai42.company.membership;

import org.springframework.http.HttpStatus;

import a509.sai42.common.exception.ErrorCode;

/**
 * 기업 연결·가입 요청 오류 코드(API 명세 3.5, 6.4).
 */
public enum MembershipErrorCode implements ErrorCode {

	JOIN_REQUEST_NOT_CANCELLABLE(HttpStatus.CONFLICT, "이미 처리되었거나 취소된 가입 요청입니다."),
	// 승인할 기업 관리자가 없음. FE는 소속 확인(6.6) 신청을 안내한다
	JOIN_APPROVAL_UNAVAILABLE(HttpStatus.CONFLICT, "기업 관리자가 없어 가입 승인을 요청할 수 없습니다. 소속 확인을 신청해 주세요."),
	// 다른 연결 회원이 있는 기업의 관리자. FE는 관리자 이전(6.8)을 먼저 안내한다. 혼자인 관리자는 탈퇴할 수 있다
	LAST_ADMIN_WITHDRAWAL_BLOCKED(HttpStatus.CONFLICT, "다른 회원에게 관리자를 넘긴 뒤 탈퇴할 수 있습니다.");

	private final HttpStatus status;
	private final String message;

	MembershipErrorCode(HttpStatus status, String message) {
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
