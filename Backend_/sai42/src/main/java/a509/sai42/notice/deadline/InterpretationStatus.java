package a509.sai42.notice.deadline;

/**
 * 일정 원문 해석 상태(ERD 123 interpretation_status, d_parse_status). SUCCEEDED면 starts_at·ends_at 중 하나 이상이 있다(123 CHECK).
 */
public enum InterpretationStatus {

	SUCCEEDED,
	FAILED,
	NOT_COLLECTED,
	NOT_APPLICABLE
}
