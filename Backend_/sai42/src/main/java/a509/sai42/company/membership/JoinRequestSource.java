package a509.sai42.company.membership;

/**
 * 가입 요청 출처(ERD 057 source).
 */
public enum JoinRequestSource {
	// 관리자가 있는 기업에 직접 가입
	DIRECT,
	// 최초 관리자가 확정되어 관리자 후보에서 바뀐 요청
	ADMIN_CANDIDATE_CONVERTED
}
