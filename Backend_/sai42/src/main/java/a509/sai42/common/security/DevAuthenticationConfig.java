package a509.sai42.common.security;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile({"local", "test"})
class DevAuthenticationConfig {

	@Bean
	DevAuthenticationFilter devAuthenticationFilter() {
		return new DevAuthenticationFilter();
	}

	// 보안 필터 체인 안에서만 실행되도록 서블릿 필터 자동 등록을 끈다.
	@Bean
	FilterRegistrationBean<DevAuthenticationFilter> devAuthenticationFilterRegistration(
		DevAuthenticationFilter filter) {
		FilterRegistrationBean<DevAuthenticationFilter> registration = new FilterRegistrationBean<>(filter);
		registration.setEnabled(false);
		return registration;
	}
}
