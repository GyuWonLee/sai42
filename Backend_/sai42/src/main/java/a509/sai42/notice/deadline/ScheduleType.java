package a509.sai42.notice.deadline;

/**
 * 공고 일정 종류(ERD 2.4.9, d_opportunity_deadlines_schedule_type). 외부 API 코드는 별도 매핑하며 알 수 없는 값을 기존 값으로 치환하지 않는다.
 */
public enum ScheduleType {

	APPLICATION,
	DOCUMENT_SUBMISSION,
	REGISTRATION,
	BRIEFING,
	PRESENTATION,
	OTHER,
	UNKNOWN,
	/**
	 * 입찰 마감(원천 bidClseDt). <b>API 응답 전용</b>: 대표 마감(representativeDeadline.type)에만 쓰고 123 schedule_type 도메인에는 없다
	 * (123의 입찰 마감 행은 APPLICATION으로 저장, 역할은 item_id {@code schedule/BID_CLOSE}). FE 요청 11-12
	 */
	BID_CLOSE
}
