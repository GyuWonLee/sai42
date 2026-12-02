package a509.sai42.notice.deadline;

/**
 * 일정이 대표 마감 후보인지 여부(API 3.12 "마감 후보 여부를 먼저 판별한다"). ERD 123에 저장 컬럼이 없어 호출자가 BE2 후보 범위 정책으로 정해 넘긴다.
 *
 * <p>일정 종류(schedule_type)만으로 정하지 않는다. 후보 범위 정책의 구체 규칙과 버전 관리 방식은 API 연결 전에 정한다.
 */
public enum ScheduleRole {

	// 대표 마감 후보. 필수 여부 NULL이면 대표 마감을 확정하지 않는다.
	DEADLINE_CANDIDATE,
	// 마감과 무관한 시작 일정·참고 일정. 필수 여부·해석 상태와 관계없이 대표 마감 계산에 쓰지 않는다.
	NON_CANDIDATE
}
