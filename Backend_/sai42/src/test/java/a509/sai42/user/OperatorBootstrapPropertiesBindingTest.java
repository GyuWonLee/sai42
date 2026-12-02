package a509.sai42.user;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * 운영 비밀(환경 변수) 이름이 실제로 운영자 계정 설정에 들어가는지. 운영 env 파일에 넣을 이름을 이 테스트로 고정한다.
 */
class OperatorBootstrapPropertiesBindingTest {

	private static final String HASH = "$2a$10$abcdefghijklmnopqrstuv0123456789ABCDEFGHIJKLMNOPQRSTU";

	@Test
	void 비밀번호_해시는_PASSWORDHASH와_PASSWORD_HASH_이름_모두_들어간다() {
		assertThat(bind("SAI42_OPERATOR_BOOTSTRAP_0_PASSWORDHASH").bootstrap().getFirst().passwordHash())
			.isEqualTo(HASH);
		assertThat(bind("SAI42_OPERATOR_BOOTSTRAP_0_PASSWORD_HASH").bootstrap().getFirst().passwordHash())
			.isEqualTo(HASH);
	}

	private static OperatorBootstrapProperties bind(String hashVariable) {
		StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
			"test-" + StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, Map.of(
			"SAI42_OPERATOR_BOOTSTRAP_0_EMAIL", "sample-b08d621c@example.invalid",
			"SAI42_OPERATOR_BOOTSTRAP_0_NAME", "운영자",
			hashVariable, HASH)));
		ConfigurationPropertySources.attach(environment);
		return Binder.get(environment).bind("sai42.operator", OperatorBootstrapProperties.class).get();
	}
}
