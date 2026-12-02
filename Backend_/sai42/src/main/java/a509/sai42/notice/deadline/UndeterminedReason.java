package a509.sai42.notice.deadline;

/**
 * 유효 마감 시각을 확정하지 못한 내부 사유. API에는 모두 statusReason DEADLINE_UNDETERMINED로 나간다(API 7.1).
 */
public enum UndeterminedReason {

	// 마감 후보의 필수 여부가 NULL(필수 판단 미적용). 후보에서 제외하지 않는다(API 3.12).
	CANDIDATE_REQUIRED_UNDETERMINED,
	// 필수로 확인된 마감 후보가 없음(마감 기준 누락).
	NO_REQUIRED_SCHEDULE,
	// 필수 마감 후보의 원문 해석 실패(해석 불가).
	REQUIRED_SCHEDULE_INTERPRETATION_FAILED,
	// 필수 마감 후보가 있지만 마감 시각(ends_at)을 쓸 수 없음: 미수집·비적용 상태이거나 ends_at 없음.
	REQUIRED_DEADLINE_UNAVAILABLE,
	// 동일 업무 키가 같은 필수 마감 후보의 ends_at이 서로 다름(해소 불가 충돌).
	SAME_TASK_DEADLINE_CONFLICT
}
