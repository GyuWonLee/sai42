package a509.sai42.integration.support;

import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;

import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;

import a509.sai42.common.logging.SensitiveDataMasker;
import a509.sai42.integration.support.ApiCallOutcome.Failure;
import a509.sai42.integration.support.ApiCallOutcome.FailureType;
import a509.sai42.integration.support.ApiCallOutcome.Success;
import tools.jackson.databind.JsonNode;

/**
 * 외부 조회 한 건을 api_call에 기록하며 실행한다. 호출 실패·원천 오류 코드·해석 실패를 구분해 남기고
 * ExternalLookupException으로 바꾼다(응답 원문은 보관하지 않는다).
 */
@Component
public class RecordedLookup {

	private final ApiCallRecorder recorder;
	private final ExternalApiFailures failures;
	private final SensitiveDataMasker masker;

	public RecordedLookup(ApiCallRecorder recorder, ExternalApiFailures failures, SensitiveDataMasker masker) {
		this.recorder = recorder;
		this.failures = failures;
		this.masker = masker;
	}

	public <T> T execute(ApiCallRequest request, Supplier<JsonNode> call, Function<JsonNode, Parsed<T>> parser) {
		return executeRecorded(request, call, parser).value();
	}

	/**
	 * execute와 같고, 해석한 값과 함께 api_call ID를 돌려준다. 응답에서 얻은 원천 행을 api_call과 연결해 저장할 때 쓴다(수집 작업).
	 */
	public <T> Recorded<T> executeRecorded(ApiCallRequest request, Supplier<JsonNode> call,
		Function<JsonNode, Parsed<T>> parser) {
		UUID callId = recorder.start(request);
		JsonNode body;
		try {
			body = call.get();
		} catch (RestClientException e) {
			Failure failure = failures.toFailure(e);
			recorder.complete(callId, failure);
			throw new ExternalLookupException(request.sourceSystem(), failure.type() + " " + failure.errorCode());
		}
		try {
			Parsed<T> parsed = parser.apply(body);
			recorder.complete(callId, new Success(200, parsed.resultCode(), parsed.resultMessage(), parsed.totalCount(),
				parsed.returnedCount(), null));
			return new Recorded<>(callId, parsed.value());
		} catch (ProviderErrorException e) {
			recorder.complete(callId, new Failure(FailureType.PROVIDER_ERROR, 200, e.resultCode, e.resultMessage,
				"PROVIDER_ERROR", masker.maskText(e.resultMessage)));
			throw new ExternalLookupException(request.sourceSystem(), "PROVIDER_ERROR " + e.resultCode);
		} catch (RuntimeException e) {
			recorder.complete(callId, new Failure(FailureType.PARSING_ERROR, 200, null, null,
				e.getClass().getSimpleName(), masker.maskText(e.getMessage())));
			throw new ExternalLookupException(request.sourceSystem(), "PARSING_ERROR");
		}
	}

	/**
	 * @param callId 041 api_call ID
	 */
	public record Recorded<T>(UUID callId, T value) {
	}

	/**
	 * 해석 결과와 api_call 결과 컬럼 값. returnedCount 0은 정상 빈 결과(SUCCESS_EMPTY)다.
	 */
	public record Parsed<T>(T value, String resultCode, String resultMessage, Long totalCount, long returnedCount) {
	}

	/**
	 * 원천이 오류 결과 코드를 돌려줌(HTTP 200이어도). 정상 0건으로 기록하지 않는다(ERD 2.3).
	 */
	public static class ProviderErrorException extends RuntimeException {

		private final String resultCode;
		private final String resultMessage;

		public ProviderErrorException(String resultCode, String resultMessage) {
			super("원천 오류 " + resultCode);
			this.resultCode = resultCode;
			this.resultMessage = resultMessage;
		}
	}
}
