package a509.sai42.auth.signup;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.affiliation.CompanyNames;

/**
 * 가입 기업명 검사(API 명세 6.2·6.3). 기존 기업은 저장된 기업명, 새 기업은 금융위(없으면 나라장터) 상호와 비교한다.
 * 법인 표기·공백·기호 차이는 같은 이름으로 보고, 비교할 이름이 없으면(공공 데이터에 없음·조회 장애) 입력값으로 진행한다.
 */
final class SignupCompanyNames {

	private SignupCompanyNames() {
	}

	/**
	 * @param expectedName 저장된 기업명 또는 공식 상호. null이면 검사하지 않는다
	 */
	static void requireMatch(String inputName, String expectedName) {
		if (CompanyNames.differs(inputName, expectedName)) {
			throw new BusinessException(AuthErrorCode.COMPANY_NAME_MISMATCH);
		}
	}
}
