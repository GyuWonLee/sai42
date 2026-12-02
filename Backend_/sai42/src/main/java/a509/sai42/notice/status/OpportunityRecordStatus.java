package a509.sai42.notice.status;

/**
 * 공고 레코드의 업무 유효 상태(ERD 2.4.1, d_opportunity_record_status). 마감 여부(OPEN/CLOSED)와 API UNKNOWN은 저장하지 않는다.
 */
public enum OpportunityRecordStatus {

	ACTIVE,
	// 공식 취소 확인. 일시적 원천 조회 누락만으로는 전환하지 않는다.
	CANCELLED
}
