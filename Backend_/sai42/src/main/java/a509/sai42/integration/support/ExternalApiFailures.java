package a509.sai42.integration.support;

import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.logging.SensitiveDataMasker;
import a509.sai42.integration.support.ApiCallOutcome.Failure;
import a509.sai42.integration.support.ApiCallOutcome.FailureType;

/**
 * RestClient 예외를 api_call 실패 기록과 업무 예외로 바꾼다.
 * RestClient 예외 메시지에는 인증키가 든 URL이 섞이므로, 원래 예외를 그대로 로그·응답에 쓰지 않고 이 클래스를 거친다.
 */
@Component
public class ExternalApiFailures {

	private final SensitiveDataMasker masker;

	public ExternalApiFailures(SensitiveDataMasker masker) {
		this.masker = masker;
	}

	public Failure toFailure(RestClientException e) {
		String message = masker.maskText(e.getMessage());
		String errorCode = e.getClass().getSimpleName();
		if (e instanceof RestClientResponseException responseException) {
			return new Failure(FailureType.HTTP_ERROR, responseException.getStatusCode().value(), null, null,
				errorCode, message);
		}
		if (e instanceof ResourceAccessException) {
			return new Failure(FailureType.TRANSPORT_ERROR, null, null, null, errorCode, message);
		}
		return new Failure(FailureType.PARSING_ERROR, null, null, null, errorCode, message);
	}

	/**
	 * 클라이언트에 돌려줄 502 업무 예외. 응답 메시지에는 외부 URL·원문을 넣지 않는다.
	 */
	public BusinessException unavailable() {
		return new BusinessException(CommonErrorCode.EXTERNAL_API_UNAVAILABLE);
	}
}
