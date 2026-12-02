package a509.sai42.integration.support;

import java.time.Instant;
import java.util.Objects;

/**
 * 외부 API 호출 결과(ERD 041 결과 컬럼).
 */
public sealed interface ApiCallOutcome {

	/**
	 * 정상 응답. returnedCount가 0이면 SUCCESS_EMPTY(정상 빈 목록), 1 이상이면 SUCCESS_WITH_DATA로 기록한다.
	 *
	 * @param response 원문을 보관할 때만 넘긴다(보관 기한 retentionUntil 필수). 보관하지 않으면 null
	 */
	record Success(
		Integer httpStatus,
		String apiResultCode,
		String apiResultMessage,
		Long totalCount,
		long returnedCount,
		StoredResponse response
	) implements ApiCallOutcome {

		public Success {
			if (returnedCount < 0) {
				throw new IllegalArgumentException("returnedCount는 0 이상이어야 합니다.");
			}
		}
	}

	/**
	 * 실패. 오류 응답을 정상 0건으로 기록하지 않는다(ERD 2.3).
	 */
	record Failure(
		FailureType type,
		Integer httpStatus,
		String apiResultCode,
		String apiResultMessage,
		String errorCode,
		String errorMessage
	) implements ApiCallOutcome {

		public Failure {
			Objects.requireNonNull(type, "type");
		}
	}

	enum FailureType {
		// 원천이 오류 결과 코드를 돌려줌(HTTP 200이어도 resultCode가 오류)
		PROVIDER_ERROR,
		// HTTP 4xx·5xx
		HTTP_ERROR,
		// 응답을 해석하지 못함
		PARSING_ERROR,
		// 연결 실패·시간 초과
		TRANSPORT_ERROR
	}

	record StoredResponse(String format, String text, Instant retentionUntil) {

		public StoredResponse {
			Objects.requireNonNull(text, "text");
			Objects.requireNonNull(retentionUntil, "retentionUntil");
		}
	}
}
