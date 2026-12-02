package a509.sai42.integration.support;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 외부 API 호출 시작 정보(ERD 041 요청 식별 컬럼). 기록 후에는 바뀌지 않는다.
 *
 * @param sourceSystem   원천 시스템. 예: NTS, FSC, DART, NPS, G2B, KIPRIS
 * @param serviceName    서비스 이름. 예: UsrInfoService02
 * @param operationName  오퍼레이션 이름. 예: getPrcrmntCorpBasicInfo02
 * @param requestParams  요청 파라미터. 인증키는 기록 시 자동으로 빠진다
 * @param requestScope   조회 범위(대상 기업·기간 등). 예: {"bizno":"..."}
 * @param syncJobId      047 수집 작업 ID. 단건 즉시 호출이면 null
 */
public record ApiCallRequest(
	String sourceSystem,
	String serviceName,
	String operationName,
	Versions versions,
	Map<String, ?> requestParams,
	Map<String, ?> requestScope,
	UUID syncJobId
) {

	public ApiCallRequest {
		Objects.requireNonNull(sourceSystem, "sourceSystem");
		Objects.requireNonNull(serviceName, "serviceName");
		Objects.requireNonNull(operationName, "operationName");
		versions = versions == null ? Versions.INITIAL : versions;
		requestParams = requestParams == null ? Map.of() : requestParams;
		requestScope = requestScope == null ? Map.of() : requestScope;
	}

	public static ApiCallRequest of(String sourceSystem, String serviceName, String operationName,
		Map<String, ?> requestParams, Map<String, ?> requestScope) {
		return new ApiCallRequest(sourceSystem, serviceName, operationName, Versions.INITIAL, requestParams,
			requestScope, null);
	}

	/**
	 * 응답 스키마·어댑터·매핑·정책 버전. 같은 원천이라도 해석 방식이 바뀌면 올린다.
	 */
	public record Versions(String schema, String adapter, String mapping, String policy) {

		public static final Versions INITIAL = new Versions("v1", "v1", "v1", "v1");
	}
}
