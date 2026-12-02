package a509.sai42.integration.procurement.notice;

/**
 * 나라장터 공고 API 호출 실패 분류.
 *
 * <p>이름이 같은 값은 ERD {@code d_call_status}의 실패 상태와 같은 의미다.
 * {@link #INCONSISTENT_RESPONSE}는 ERD에 대응 값이 없어 저장 시 매핑을 팀과 정해야 한다.
 * 어느 경우든 정상 0건({@code SUCCESS_EMPTY})으로 저장하면 안 된다.</p>
 */
public enum BidNoticeApiFailureType {

	/** 연결 실패·타임아웃 등 응답을 받지 못함. */
	TRANSPORT_ERROR,

	/** HTTP 4xx·5xx 응답. */
	HTTP_ERROR,

	/** 2xx 응답이지만 확인된 JSON 구조로 읽을 수 없음(빈 본문, XML, 필수 header·body·totalCount 누락 포함). */
	PARSING_ERROR,

	/** 제공기관 결과코드가 정상({@code 00})이 아님. */
	PROVIDER_ERROR,

	/** 구조는 읽었지만 내용이 서로 맞지 않음(예: totalCount가 양수인데 범위 안 페이지의 items가 비어 있음). */
	INCONSISTENT_RESPONSE
}
