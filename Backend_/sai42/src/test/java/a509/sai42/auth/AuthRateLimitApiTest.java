package a509.sai42.auth;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import a509.sai42.auth.verification.EmailVerificationService;
import a509.sai42.auth.verification.EmailVerificationService.IssuedCode;
import a509.sai42.common.ratelimit.RateLimitWindows;
import a509.sai42.integration.nts.NtsBusinessStatusClient;
import a509.sai42.integration.nts.NtsBusinessStatusClient.NtsBusinessStatus;
import a509.sai42.support.IntegrationTest;

/**
 * 인증 API 호출 제한(ERD 11.6.2): 로그인 계정, 이메일 발송 IP, 가입 중 기업 확인 challenge. 초과는 429 + Retry-After.
 * 다른 테스트의 카운터와 섞이지 않도록 요청마다 테스트 전용 IP를 쓴다. 고정 윈도라 반복 호출 전에 윈도에 남은 시간을 확보한다
 * (경계를 넘으면 새 윈도에서 다시 세어 429가 나지 않음).
 */
@IntegrationTest
@AutoConfigureMockMvc
class AuthRateLimitApiTest {

	@Autowired
	MockMvc mockMvc;

	@Autowired
	EmailVerificationService emailVerification;

	@MockitoBean
	NtsBusinessStatusClient nts;

	@Test
	void 같은_계정으로_15분에_10번을_넘게_로그인하면_429다() throws Exception {
		String email = "nobody-" + UUID.randomUUID() + "@sai42.co.kr";
		RateLimitWindows.awaitRoom(Duration.ofMinutes(15), Duration.ofSeconds(30));
		for (int i = 0; i < 10; i++) {
			// IP를 바꿔도 계정 기준으로 센다
			perform(login(email), uniqueIp()).andExpect(status().isUnauthorized());
		}

		perform(login(email), uniqueIp())
			.andExpect(status().isTooManyRequests())
			.andExpect(jsonPath("$.error.code").value("TOO_MANY_REQUESTS"))
			.andExpect(header().exists(HttpHeaders.RETRY_AFTER));
	}

	@Test
	void 같은_IP에서_1시간에_30번을_넘게_인증_메일을_요청하면_429다() throws Exception {
		String ip = uniqueIp();
		RateLimitWindows.awaitRoom(Duration.ofHours(1), Duration.ofMinutes(1));
		for (int i = 0; i < 30; i++) {
			perform(issue("ip-" + UUID.randomUUID() + "@sai42.co.kr"), ip).andExpect(status().isCreated());
		}

		perform(issue("ip-" + UUID.randomUUID() + "@sai42.co.kr"), ip)
			.andExpect(status().isTooManyRequests())
			.andExpect(header().exists(HttpHeaders.RETRY_AFTER));
		perform(issue("ip-" + UUID.randomUUID() + "@sai42.co.kr"), uniqueIp()).andExpect(status().isCreated());
	}

	@Test
	void 같은_challenge로_1분에_10번을_넘게_기업_확인을_하면_외부_조회_전에_429다() throws Exception {
		when(nts.lookup(anyString())).thenReturn(new NtsBusinessStatus("03", "폐업자", null));
		String email = "lookup-" + UUID.randomUUID() + "@sai42.co.kr";
		IssuedCode issued = emailVerification.issue(email);
		String proof = emailVerification.confirm(issued.challengeId(), email, issued.devCode())
			.emailVerificationProof();
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		RateLimitWindows.awaitRoom(Duration.ofMinutes(1), Duration.ofSeconds(20));
		for (int i = 0; i < 10; i++) {
			perform(signup(email, issued.challengeId(), proof, brn), uniqueIp())
				.andExpect(status().isUnprocessableContent())
				.andExpect(jsonPath("$.error.code").value("BUSINESS_NOT_ACTIVE"));
		}

		perform(signup(email, issued.challengeId(), proof, brn), uniqueIp())
			.andExpect(status().isTooManyRequests())
			.andExpect(header().exists(HttpHeaders.RETRY_AFTER));
		verify(nts, times(10)).lookup(brn);
	}

	private ResultActions perform(MockHttpServletRequestBuilder request, String ip) throws Exception {
		return mockMvc.perform(request.with(servletRequest -> {
			servletRequest.setRemoteAddr(ip);
			return servletRequest;
		}));
	}

	private static MockHttpServletRequestBuilder login(String email) {
		return post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"" + email + "\",\"password\":\"Wrong123!\"}");
	}

	private static MockHttpServletRequestBuilder issue(String email) {
		return post("/api/v1/auth/email-verifications").contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"" + email + "\"}");
	}

	private static MockHttpServletRequestBuilder signup(String email, UUID challengeId, String proof, String brn) {
		return post("/api/v1/auth/signup").contentType(MediaType.APPLICATION_JSON)
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.content("""
				{"email":"%s","password":"Sai42pass!","name":"홍길동","challengeId":"%s",
				 "emailVerificationProof":"%s","businessRegistrationNumber":"%s","companyName":"테스트",
				 "interestIndustries":["TEST_AI"]}
				""".formatted(email, challengeId, proof, brn));
	}

	// 문서용 대역(198.18.0.0/15) 안에서 무작위로 고른다
	private static String uniqueIp() {
		ThreadLocalRandom random = ThreadLocalRandom.current();
		return "198." + (18 + random.nextInt(2)) + "." + random.nextInt(256) + "." + random.nextInt(1, 255);
	}
}
