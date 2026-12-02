package a509.sai42.common.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class DevAuthenticationConfigTest {

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withUserConfiguration(DevAuthenticationConfig.class);

	@Test
	void dev_prod_프로필에서는_임시_인증_필터가_만들어지지_않는다() {
		for (String profile : new String[] {"dev", "prod"}) {
			runner.withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
				.run(context -> assertThat(context).doesNotHaveBean(DevAuthenticationFilter.class));
		}
	}

	@Test
	void local_test_프로필에서만_임시_인증_필터가_만들어진다() {
		for (String profile : new String[] {"local", "test"}) {
			runner.withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
				.run(context -> assertThat(context).hasSingleBean(DevAuthenticationFilter.class));
		}
	}
}
