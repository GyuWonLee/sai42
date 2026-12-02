package a509.sai42.integration.support;

/**
 * 사업자번호 표기. 원천마다 하이픈 포함 형식(xxx-xx-xxxxx)만 받는 조회가 있다(KIPRIS 법인 출원인, NTIS 과제 검색).
 */
public final class BusinessRegistrationNumbers {

	private BusinessRegistrationNumbers() {
	}

	/**
	 * @param digits 숫자 10자리
	 */
	public static String hyphenated(String digits) {
		return digits.substring(0, 3) + "-" + digits.substring(3, 5) + "-" + digits.substring(5);
	}
}
