package a509.sai42.company.membership;

/**
 * 가입 요청 상태(ERD 057, DOMAIN d_company_join_requests_request_status).
 */
public enum JoinRequestStatus {
	PENDING,
	APPROVED,
	REJECTED,
	CANCELLED
}
