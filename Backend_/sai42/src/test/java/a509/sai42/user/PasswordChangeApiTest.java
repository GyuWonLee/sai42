package a509.sai42.user;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.auth.session.RefreshCookies;
import a509.sai42.common.ratelimit.RateLimitWindows;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.support.IntegrationTest;
import jakarta.servlet.http.Cookie;

/**
 * 계정 설정: 본인 비밀번호 변경(PUT /users/me/password)과 현재 비밀번호 확인 시도 제한(탈퇴와 공용).
 */
@IntegrationTest
@AutoConfigureMockMvc
class PasswordChangeApiTest {

	private static final String PATH = "/api/v1/users/me/password";
	private static final String PASSWORD = "Sai42-password!";
	private static final String NEW_PASSWORD = "New42-pass!";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Test
	void 바꾸면_새_비밀번호로만_로그인되고_지금_세션만_남는다() throws Exception {
		String email = email();
		createUser(email);
		MvcResult here = login(email, PASSWORD).andExpect(status().isOk()).andReturn();
		Cookie otherDevice = refreshCookie(login(email, PASSWORD).andExpect(status().isOk()).andReturn());
		String access = JsonPath.read(here.getResponse().getContentAsString(), "$.data.accessToken");

		mockMvc.perform(put(PATH).header(HttpHeaders.AUTHORIZATION, "Bearer " + access)
				.contentType(MediaType.APPLICATION_JSON).content(body(PASSWORD, NEW_PASSWORD)))
			.andExpect(status().isNoContent());

		refresh(refreshCookie(here)).andExpect(status().isOk());
		refresh(otherDevice).andExpect(status().isUnauthorized());
		login(email, PASSWORD).andExpect(status().isUnauthorized());
		login(email, NEW_PASSWORD).andExpect(status().isOk());
	}

	@Test
	void 입력_실수는_세지_않고_현재_비밀번호_확인은_탈퇴와_함께_15분_5회까지다() throws Exception {
		UUID userId = createUser(email());
		RateLimitWindows.awaitRoom(Duration.ofMinutes(15), Duration.ofSeconds(30));

		// 정책 위반·현재와 같은 비밀번호는 현재 비밀번호를 대보지 않으므로 세지 않는다
		for (int i = 0; i < 3; i++) {
			change(userId, PASSWORD, "short").andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.error.code").value("PASSWORD_POLICY_VIOLATION"));
			change(userId, PASSWORD, PASSWORD).andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		}
		for (int i = 0; i < 4; i++) {
			change(userId, "Wrong42-pass!", NEW_PASSWORD).andExpect(status().isUnprocessableEntity())
				.andExpect(jsonPath("$.error.code").value("PASSWORD_MISMATCH"));
		}
		// 탈퇴 재확인도 같은 카운터를 쓴다(5번째)
		as(userId, delete("/api/v1/users/me").contentType(MediaType.APPLICATION_JSON)
				.content("{\"password\":\"Wrong42-pass!\"}"))
			.andExpect(status().isUnprocessableEntity());

		change(userId, PASSWORD, NEW_PASSWORD).andExpect(status().isTooManyRequests())
			.andExpect(jsonPath("$.error.code").value("TOO_MANY_REQUESTS"))
			.andExpect(header().exists(HttpHeaders.RETRY_AFTER));
		as(userId, delete("/api/v1/users/me").contentType(MediaType.APPLICATION_JSON)
				.content("{\"password\":\"" + PASSWORD + "\"}"))
			.andExpect(status().isTooManyRequests());
	}

	@Test
	void 탈퇴한_계정은_401이고_비어_있으면_422() throws Exception {
		UUID userId = createUser(email());
		change(userId, null, NEW_PASSWORD).andExpect(status().isUnprocessableEntity())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));

		transactionTemplate.executeWithoutResult(status -> users.findById(userId).orElseThrow()
			.withdraw(Instant.now(), passwordEncoder.encode("x")));
		change(userId, PASSWORD, NEW_PASSWORD).andExpect(status().isUnauthorized());
	}

	private ResultActions change(UUID userId, String current, String next) throws Exception {
		return as(userId, put(PATH).contentType(MediaType.APPLICATION_JSON).content(body(current, next)));
	}

	private static String body(String current, String next) {
		return "{\"currentPassword\":" + (current == null ? "null" : "\"" + current + "\"")
			+ ",\"newPassword\":\"" + next + "\"}";
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private ResultActions login(String email, String password) throws Exception {
		return mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}")
			.with(request -> {
				request.setRemoteAddr(uniqueIp());
				return request;
			}));
	}

	private ResultActions refresh(Cookie cookie) throws Exception {
		return mockMvc.perform(post("/api/v1/auth/token/refresh").cookie(cookie));
	}

	private static Cookie refreshCookie(MvcResult result) {
		return new Cookie(RefreshCookies.NAME, result.getResponse().getCookie(RefreshCookies.NAME).getValue());
	}

	private UUID createUser(String email) {
		return users.save(User.signUp(email, "회원", passwordEncoder.encode(PASSWORD), Instant.now())).getId();
	}

	private static String email() {
		return "pw-" + UUID.randomUUID() + "@sai42.co.kr";
	}

	private static String uniqueIp() {
		ThreadLocalRandom random = ThreadLocalRandom.current();
		return "10." + random.nextInt(256) + "." + random.nextInt(256) + "." + random.nextInt(1, 255);
	}
}
