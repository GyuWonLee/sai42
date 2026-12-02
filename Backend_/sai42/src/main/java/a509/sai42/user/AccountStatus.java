package a509.sai42.user;

/**
 * 계정 상태(ERD 043, DOMAIN d_account_status). 탈퇴 계정은 이메일 UNIQUE에서 빠져 같은 이메일로 재가입할 수 있다.
 */
public enum AccountStatus {
	ACTIVE,
	SUSPENDED,
	WITHDRAWN
}
