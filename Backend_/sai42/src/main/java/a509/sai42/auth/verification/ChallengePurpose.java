package a509.sai42.auth.verification;

/**
 * 이메일 인증 코드의 용도(ERD 151 purpose). 같은 표·상태 전이를 쓰고 용도로만 나뉜다. 한 용도의 코드는 다른 용도에 쓸 수 없다.
 */
public enum ChallengePurpose {

	/** 가입 이메일 인증(API 6.1). 이미 가입한 이메일이면 발급하지 않는다 */
	SIGNUP("SIGNUP_EMAIL"),
	/** 로그인 전 비밀번호 재설정(API 6.19B). 가입 여부가 드러나지 않게 계정이 없어도 발급한다 */
	PASSWORD_RESET("PASSWORD_RESET");

	private final String code;

	ChallengePurpose(String code) {
		this.code = code;
	}

	/** 151 purpose 값 */
	String code() {
		return code;
	}
}
