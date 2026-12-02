package a509.sai42.company.profile;

/**
 * 연결 회원 판정 SQL(회원·관리자, 연결됨, 소속 종료 안 됨, 계정 활성). 연결 회원용 프로필 확정과 공개 정보 정기 갱신이 같은 기준을 쓴다.
 */
public final class ConnectedMembers {

	private ConnectedMembers() {
	}

	/**
	 * @param companyIdExpr 기업 ID SQL 식(예: :companyId, c.id)
	 */
	public static String exists(String companyIdExpr) {
		return """
			EXISTS (SELECT 1 FROM company_members m JOIN users u ON u.id = m.user_id
			    WHERE m.company_id = %s AND m.company_role IN ('MEMBER', 'ADMIN')
			      AND m.connection_status = 'CONNECTED' AND m.ended_at IS NULL AND u.account_status = 'ACTIVE')"""
			.formatted(companyIdExpr);
	}
}
