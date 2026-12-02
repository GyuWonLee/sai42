package a509.sai42.user;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 운영자 계정 초기 생성 목록(sai42.operator.bootstrap). 운영 비밀 환경 변수로 넣는다
 * (예: SAI42_OPERATOR_BOOTSTRAP_0_EMAIL, _NAME, _PASSWORDHASH. 예전 이름 _PASSWORD_HASH도 들어간다). 비어 있으면
 * 아무것도 하지 않는다.
 *
 * @param bootstrap 만들 운영자 계정. 비밀번호는 BCrypt 해시만(원문 금지)
 */
@ConfigurationProperties(prefix = "sai42.operator")
public record OperatorBootstrapProperties(List<Account> bootstrap) {

	public OperatorBootstrapProperties {
		bootstrap = bootstrap == null ? List.of() : List.copyOf(bootstrap);
	}

	/**
	 * @param email        로그인 이메일
	 * @param name         표시 이름
	 * @param passwordHash BCrypt 해시($2a$·$2b$·$2y$)
	 */
	public record Account(String email, String name, String passwordHash) {
	}
}
