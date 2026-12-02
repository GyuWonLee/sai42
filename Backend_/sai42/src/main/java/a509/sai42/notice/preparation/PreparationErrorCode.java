package a509.sai42.notice.preparation;

import org.springframework.http.HttpStatus;

import a509.sai42.common.exception.ErrorCode;

/**
 * 준비·체크리스트 전용 오류 코드(API 7.5·7.7).
 */
public enum PreparationErrorCode implements ErrorCode {

	/** 요청의 공고 버전이 준비의 현재 공고 버전과 다르다. error.details.currentNoticeVersionId로 최신 버전을 준다. */
	NOTICE_VERSION_CHANGED(HttpStatus.PRECONDITION_FAILED, "공고가 바뀌었습니다. 최신 공고 버전으로 다시 확인해 주세요.");

	private final HttpStatus status;
	private final String message;

	PreparationErrorCode(HttpStatus status, String message) {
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
