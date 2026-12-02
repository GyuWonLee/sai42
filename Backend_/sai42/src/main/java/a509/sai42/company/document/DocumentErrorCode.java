package a509.sai42.company.document;

import org.springframework.http.HttpStatus;

import a509.sai42.common.exception.ErrorCode;

/**
	* 기업 문서 오류 코드(API 명세 6.12A).
	*/
public enum DocumentErrorCode implements ErrorCode {

	// 브라우저가 바로 보여주지 못하는 형식이고 변환본도 없다. error.details.viewStatus에 보기 상태를 담는다
	DOCUMENT_VIEW_NOT_AVAILABLE(HttpStatus.CONFLICT, "이 문서는 화면에서 바로 볼 수 없습니다."),
	DOCUMENT_SECURITY_REPROCESS_BLOCKED(HttpStatus.CONFLICT,
		"안전한 자동 처리를 확인할 수 없어 같은 자료를 다시 읽을 수 없습니다. 필요한 값은 직접 입력해 주세요.");

	private final HttpStatus status;
	private final String message;

	DocumentErrorCode(HttpStatus status, String message) {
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
