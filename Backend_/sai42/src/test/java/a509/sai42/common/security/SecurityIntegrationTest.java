package a509.sai42.common.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.support.IntegrationTest;

@IntegrationTest
@AutoConfigureMockMvc
@Import(SecurityIntegrationTest.SecurityTestController.class)
class SecurityIntegrationTest {

	private static final String REQUEST_ID_PATTERN = "^req_[0-9A-HJKMNP-TV-Z]{26}$";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	JwtTokenProvider jwtTokenProvider;

	@Autowired
	JwtEncoder jwtEncoder;

	@Autowired
	JwtProperties jwtProperties;

	@Autowired
	JwtDecoder jwtDecoder;

	@Test
	void 유효한_access_토큰이면_CurrentUser로_사용자_ID를_받는다() throws Exception {
		UUID userId = UUID.randomUUID();
		String token = jwtTokenProvider.issueAccessToken(userId, "sid-1", "g1").value();

		mockMvc.perform(get("/test/security/me").header("Authorization", "Bearer " + token))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data").value(userId.toString()));
	}

	@Test
	void 토큰이_없으면_401_AUTHENTICATION_REQUIRED를_공통_형식으로_응답한다() throws Exception {
		mockMvc.perform(get("/test/security/me"))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.success").value(false))
			.andExpect(jsonPath("$.error.code").value("AUTHENTICATION_REQUIRED"))
			.andExpect(jsonPath("$.meta.requestId").value(matchesPattern(REQUEST_ID_PATTERN)));
	}

	@Test
	void 만료된_토큰은_401_TOKEN_EXPIRED로_구분한다() throws Exception {
		mockMvc.perform(get("/test/security/me").header("Authorization", "Bearer " + expiredAccessToken()))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("TOKEN_EXPIRED"));
	}

	@Test
	void nbf가_미래인_토큰은_아직_사용할_수_없다() throws Exception {
		Instant now = Instant.now();
		JwtClaimsSet claims = JwtClaimsSet.builder()
			.issuer(JwtProperties.ISSUER)
			.subject(UUID.randomUUID().toString())
			.issuedAt(now)
			.notBefore(now.plus(Duration.ofMinutes(10)))
			.expiresAt(now.plus(Duration.ofMinutes(15)))
			.build();
		String token = jwtEncoder.encode(JwtEncoderParameters.from(
			JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();

		mockMvc.perform(get("/test/security/me").header("Authorization", "Bearer " + token))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("AUTHENTICATION_REQUIRED"));
	}

	@Test
	void 서명이_변조된_토큰은_401_AUTHENTICATION_REQUIRED다() throws Exception {
		String token = jwtTokenProvider.issueAccessToken(UUID.randomUUID(), "sid-1", "g1").value();
		String tampered = token.substring(0, token.length() - 4) + "AAAA";

		mockMvc.perform(get("/test/security/me").header("Authorization", "Bearer " + tampered))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("AUTHENTICATION_REQUIRED"));
	}

	@Test
	void access_토큰에는_ERD_최소_claim을_담는다() {
		UUID userId = UUID.randomUUID();
		Jwt jwt = jwtDecoder.decode(jwtTokenProvider.issueAccessToken(userId, "sid-1", "g1").value());

		assertThat(jwt.getSubject()).isEqualTo(userId.toString());
		assertThat(jwt.getAudience()).containsExactly("sai42-api");
		assertThat(jwt.getClaimAsString("sid")).isEqualTo("sid-1");
		assertThat(jwt.getClaimAsString("authGeneration")).isEqualTo("g1");
		assertThat(jwt.getId()).isNotBlank();
		assertThat(jwt.getIssuedAt()).isNotNull();
	}

	@Test
	void aud가_없거나_다른_토큰은_401_AUTHENTICATION_REQUIRED다() throws Exception {
		Instant now = Instant.now();
		for (List<String> audience : List.of(List.<String>of(), List.of("other-api"))) {
			JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
				.issuer(JwtProperties.ISSUER)
				.subject(UUID.randomUUID().toString())
				.issuedAt(now)
				.expiresAt(now.plus(Duration.ofMinutes(15)));
			if (!audience.isEmpty()) {
				claims.audience(audience);
			}
			String token = jwtEncoder.encode(JwtEncoderParameters.from(
				JwsHeader.with(MacAlgorithm.HS256).build(), claims.build())).getTokenValue();

			mockMvc.perform(get("/test/security/me").header("Authorization", "Bearer " + token))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("AUTHENTICATION_REQUIRED"));
		}
	}

	@Test
	void test_프로필에서는_임시_인증_헤더로_로그인할_수_있다() throws Exception {
		UUID userId = UUID.randomUUID();

		mockMvc.perform(get("/test/security/me").header(DevAuthenticationFilter.HEADER, userId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data").value(userId.toString()));
	}

	@Test
	void 공개_경로는_토큰_없이_컨트롤러까지_도달한다() throws Exception {
		// 본문 없는 가입 전 사업자 확인 요청이 401이 아니라 400(본문 해석 단계)이면 공개 경로로 컨트롤러까지 온 것이다.
		mockMvc.perform(post("/api/v1/auth/business-lookups"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
	}

	@Test
	void 공개_경로는_만료된_access_헤더가_붙어도_컨트롤러까지_도달한다() throws Exception {
		String token = expiredAccessToken();

		mockMvc.perform(post("/api/v1/auth/business-lookups").header("Authorization", "Bearer " + token))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
		// 보호된 경로는 그대로 만료를 구분해 401로 막는다
		mockMvc.perform(get("/test/security/me").header("Authorization", "Bearer " + token))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("TOKEN_EXPIRED"));
	}

	@Test
	void 헬스_체크는_토큰_없이_조회한다() throws Exception {
		mockMvc.perform(get("/actuator/health/liveness"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.status").value("UP"));

		// 테스트에는 Redis가 없어 readiness는 DOWN일 수 있다. 인증 없이 도달하는지만 확인한다.
		for (String path : new String[] {"/actuator/health", "/actuator/health/readiness"}) {
			mockMvc.perform(get(path))
				.andExpect(status().is(not(401)));
		}
	}

	// 한 시간 전에 발급해 이미 만료된 access 토큰
	private String expiredAccessToken() {
		Clock past = Clock.fixed(Instant.now().minus(Duration.ofHours(1)), ZoneOffset.UTC);
		return new JwtTokenProvider(jwtEncoder, jwtProperties, past)
			.issueAccessToken(UUID.randomUUID(), "sid-1", "g1").value();
	}

	@RestController
	static class SecurityTestController {

		@GetMapping("/test/security/me")
		ApiResponse<UUID> me(@CurrentUser UUID userId) {
			return ApiResponse.ok(userId);
		}
	}
}
