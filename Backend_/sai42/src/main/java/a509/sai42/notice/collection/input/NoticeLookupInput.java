package a509.sai42.notice.collection.input;

import a509.sai42.integration.procurement.notice.NoticeConditionApiClient;

/**
 * 공고 1건에 대해 목록 조회 뒤 따로 부르는 조건 조회 입력({@link a509.sai42.integration.procurement.notice.NoticeConditionApiClient}의 세 오퍼레이션).
 * 목록 행·첨부 목록은 목록 조회 자체에서 나오므로 여기에 넣지 않는다.
 */
public enum NoticeLookupInput {

	/** 용역 기초금액조회 */
	BASIS_AMOUNT(NoticeConditionApiClient.SERVICE_BASE_AMOUNT_OPERATION),
	/** 면허제한정보조회 */
	LICENSE_LIMIT(NoticeConditionApiClient.LICENSE_LIMIT_OPERATION),
	/** 참가가능지역정보조회 */
	PARTICIPATION_REGION(NoticeConditionApiClient.PARTICIPABLE_REGION_OPERATION);

	private final String operationName;

	NoticeLookupInput(String operationName) {
		this.operationName = operationName;
	}

	/** 041 {@code operation_name}에 기록되는 값. */
	public String operationName() {
		return operationName;
	}
}
