package a509.sai42.user;

/**
 * 기업 정보·문서 변경자처럼 다른 회원에게 보여 주는 이름. 탈퇴한 회원은 이름 대신 {@value #WITHDRAWN_NAME}으로 보인다.
 */
public final class UserDisplayNames {

	public static final String WITHDRAWN_NAME = "탈퇴한 회원";

	private UserDisplayNames() {
	}

	/**
	 * users 별칭으로 보여 줄 이름 SQL 식.
	 *
	 * @param alias users 테이블 별칭(예: u)
	 */
	public static String sql(String alias) {
		return "CASE WHEN %1$s.account_status = 'WITHDRAWN' THEN '%2$s' ELSE %1$s.display_name END"
			.formatted(alias, WITHDRAWN_NAME);
	}
}
