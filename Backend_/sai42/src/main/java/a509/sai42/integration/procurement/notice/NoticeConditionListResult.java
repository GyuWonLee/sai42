package a509.sai42.integration.procurement.notice;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 기초금액·면허제한·참가가능지역 조회 1회의 정상 결과.
 *
 * <p>{@link ServiceNoticeListResult}와 같은 값을 담는다. {@code rawResponse}는 서비스키를 가린 XML 원문이다.
 * DB 저장(026·028~031·041)은 이 클래스의 책임이 아니다. 원문과 항목은 로그에 남기지 않도록 {@link #toString()}에서 제외한다.</p>
 *
 * @param outcome  결과 구분. 이름은 용역 공고 목록용이지만 의미(항목 있음 / 조건에 맞는 항목 없음 / 범위 밖 페이지)는 같다
 * @param rawItems 응답 {@code <item>}마다 직계 자식 {요소명: 텍스트} 원문(변환 없음, {@code items}와 같은 순서). 003 구성 요소
 *                 원문 해시 대상
 */
public record NoticeConditionListResult<T>(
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
		List<T> items,
		List<Map<String, String>> rawItems,
		String responseFormat,
		String rawResponse,
		String rawResponseHashAlgorithm,
		String rawResponseHash
) {

	public NoticeConditionListResult {
		requestParams = Map.copyOf(requestParams);
		items = List.copyOf(items);
		rawItems = rawItems.stream().map(item -> java.util.Collections.unmodifiableMap(
			new java.util.LinkedHashMap<>(item))).toList();
		if (rawItems.size() != items.size()) {
			throw new IllegalArgumentException("rawItems와 items의 건수가 다릅니다.");
		}
	}

	public int returnedCount() {
		return items.size();
	}

	@Override
	public String toString() {
		return ("NoticeConditionListResult[operation=%s, outcome=%s, httpStatus=%d, resultCode=%s, totalCount=%d, "
				+ "pageNo=%d, numOfRows=%d, returnedCount=%d, elapsedMs=%d, rawResponseHash=%s]")
				.formatted(operationName, outcome, httpStatus, resultCode, totalCount,
						pageNo, numOfRows, returnedCount(), elapsed.toMillis(), rawResponseHash);
	}
}
