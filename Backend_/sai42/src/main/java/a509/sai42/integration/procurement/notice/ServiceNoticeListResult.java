package a509.sai42.integration.procurement.notice;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;

/**
 * 용역 공고 목록 조회 1회의 정상 결과.
 *
 * <p>추후 {@code api_call} 기록에 필요한 값을 함께 담는다. DB 저장은 이 클래스의 책임이 아니다.</p>
 * <ul>
 *   <li>{@code requestParams}: 서비스키를 뺀 요청 파라미터({@code request_params_json} 후보)</li>
 *   <li>{@code rawResponse}: 서비스키를 가린 원문 응답 텍스트, {@code rawResponseHash}: 그 UTF-8 바이트의 해시</li>
 * </ul>
 *
 * <p>원문과 공고 목록은 로그에 남기지 않도록 {@link #toString()}에서 제외한다.</p>
 */
public record ServiceNoticeListResult(
		String serviceName,
		String operationName,
		Map<String, String> requestParams,
		Instant requestedAt,
		Instant completedAt,
		Duration elapsed,
		int httpStatus,
		String resultCode,
		String resultMessage,
		long totalCount,
		int pageNo,
		int numOfRows,
		ServiceNoticeListOutcome outcome,
		List<ServiceNoticeItem> items,
		String responseFormat,
		String rawResponse,
		String rawResponseHashAlgorithm,
		String rawResponseHash
) {

	public ServiceNoticeListResult {
		requestParams = Map.copyOf(requestParams);
		items = List.copyOf(items);
	}

	public int returnedCount() {
		return items.size();
	}

	@Override
	public String toString() {
		return ("ServiceNoticeListResult[operation=%s, outcome=%s, httpStatus=%d, resultCode=%s, totalCount=%d, "
				+ "pageNo=%d, numOfRows=%d, returnedCount=%d, elapsedMs=%d, rawResponseHash=%s]")
				.formatted(operationName, outcome, httpStatus, resultCode, totalCount,
						pageNo, numOfRows, returnedCount(), elapsed.toMillis(), rawResponseHash);
	}
}
