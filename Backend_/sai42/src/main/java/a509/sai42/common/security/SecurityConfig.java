package a509.sai42.common.security;

import java.util.ArrayList;
import java.util.List;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * 인증 정책(API 명세 3.1).
 * - 매 요청은 Bearer access JWT만 검증한다. 계정 상태·기업 권한은 각 API가 RDB로 확인한다.
 * - 인증 없이 여는 경로는 여기서만 관리한다. 다른 모듈에서 필요하면 이 목록에 추가한다.
 * - 공개 경로는 Bearer 헤더를 읽지 않는다. 만료된 access가 붙은 refresh·로그인이 컨트롤러 전에 401이 되지 않게 한다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SecurityConfig.CorsProperties.class)
public class SecurityConfig {

	// 가입 전 API는 이메일 인증 완료 증명, refresh·logout은 refresh 쿠키를 각 API가 직접 검사한다.
	private static final String[] PUBLIC_POST_PATHS = {
		"/api/v1/auth/email-verifications",
		"/api/v1/auth/email-verifications/*/resends",
		"/api/v1/auth/email-verifications/*/confirmations",
		"/api/v1/auth/password-resets",
		"/api/v1/auth/password-resets/*/resends",
		"/api/v1/auth/password-resets/*/completions",
		"/api/v1/auth/business-lookups",
		"/api/v1/auth/signup",
		"/api/v1/auth/login",
		"/api/v1/auth/token/refresh",
		"/api/v1/auth/logout"
	};

	// springdoc은 local·dev에서만 켜진다(prod는 경로 자체가 비활성).
	private static final String[] PUBLIC_GET_PATHS = {
		"/actuator/health",
		"/actuator/health/liveness",
		"/actuator/health/readiness",
		"/swagger-ui.html",
		"/swagger-ui/**",
		"/v3/api-docs/**",
		// 가입 화면의 관심 분야 코드 목록
		"/api/v1/interest-fields",
		// 가입 화면의 약관 목록·본문(6.23)
		"/api/v1/policy-documents",
		"/api/v1/policy-documents/*",
		// local 저장소 서명 URL(서명·만료 시각으로 접근 제한)
		"/internal/v1/files"
	};

	// 인증 없이 여는 경로. permitAll과 Bearer 헤더 무시가 같은 판단을 쓴다
	private static final RequestMatcher PUBLIC_PATHS = publicPaths();

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http,
		RestAuthenticationEntryPoint authenticationEntryPoint,
		RestAccessDeniedHandler accessDeniedHandler,
		ObjectProvider<DevAuthenticationFilter> devAuthenticationFilter) throws Exception {
		http
			.csrf(AbstractHttpConfigurer::disable)
			.cors(Customizer.withDefaults())
			.httpBasic(AbstractHttpConfigurer::disable)
			.formLogin(AbstractHttpConfigurer::disable)
			.logout(AbstractHttpConfigurer::disable)
			.requestCache(AbstractHttpConfigurer::disable)
			.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
			.authorizeHttpRequests(authorize -> authorize
				.requestMatchers(PUBLIC_PATHS).permitAll()
				.requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
				.anyRequest().authenticated())
			.oauth2ResourceServer(resourceServer -> resourceServer
				.bearerTokenResolver(publicPathsWithoutBearer())
				.jwt(Customizer.withDefaults())
				.authenticationEntryPoint(authenticationEntryPoint)
				.accessDeniedHandler(accessDeniedHandler))
			.exceptionHandling(exceptions -> exceptions
				.authenticationEntryPoint(authenticationEntryPoint)
				.accessDeniedHandler(accessDeniedHandler));

		devAuthenticationFilter.ifAvailable(
			filter -> http.addFilterBefore(filter, BearerTokenAuthenticationFilter.class));
		return http.build();
	}

	/**
	 * 공개 경로에서는 토큰이 없는 것으로 본다. Spring은 permitAll 경로에서도 헤더가 있으면 먼저 검증해 401을 내므로,
	 * FE가 만료된 access를 붙여 보낸 refresh가 쿠키 검사 전에 막혀 로그아웃되던 문제를 막는다. 공개 경로는 원래
	 * access를 권한에 쓰지 않으므로 열리는 권한은 없다. 그 밖의 경로는 기본 방식(Authorization 헤더) 그대로다.
	 */
	static BearerTokenResolver publicPathsWithoutBearer() {
		DefaultBearerTokenResolver header = new DefaultBearerTokenResolver();
		return request -> PUBLIC_PATHS.matches(request) ? null : header.resolve(request);
	}

	private static RequestMatcher publicPaths() {
		PathPatternRequestMatcher.Builder paths = PathPatternRequestMatcher.withDefaults();
		List<RequestMatcher> matchers = new ArrayList<>();
		for (String path : PUBLIC_POST_PATHS) {
			matchers.add(paths.matcher(HttpMethod.POST, path));
		}
		for (String path : PUBLIC_GET_PATHS) {
			matchers.add(paths.matcher(HttpMethod.GET, path));
		}
		return new OrRequestMatcher(matchers);
	}

	// refresh 쿠키를 주고받으므로 허용 출처를 명시하고 credentials를 허용한다.
	@Bean
	CorsConfigurationSource corsConfigurationSource(CorsProperties properties) {
		CorsConfiguration configuration = new CorsConfiguration();
		configuration.setAllowedOrigins(properties.allowedOrigins());
		configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
		configuration.setAllowedHeaders(List.of("*"));
		configuration.setExposedHeaders(List.of("X-Request-Id", "Retry-After"));
		configuration.setAllowCredentials(true);
		UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
		source.registerCorsConfiguration("/api/**", configuration);
		return source;
	}

	@ConfigurationProperties(prefix = "sai42.cors")
	record CorsProperties(List<String> allowedOrigins) {

		CorsProperties {
			allowedOrigins = allowedOrigins == null ? List.of() : List.copyOf(allowedOrigins);
		}
	}
}
