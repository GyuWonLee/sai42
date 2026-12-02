package a509.sai42.company.api;

/**
 * 기업 연결 상태(API 명세 4.1, ERD 140 connection_status). 화면 표시용이며, 권한은 CompanyRole과 함께 판단한다.
 */
public enum ConnectionStatus {

	UNLINKED,
	AFFILIATION_REQUIRED,
	AFFILIATION_IN_PROGRESS,
	JOIN_APPROVAL_PENDING,
	CONNECTED,
	REJECTED
}
