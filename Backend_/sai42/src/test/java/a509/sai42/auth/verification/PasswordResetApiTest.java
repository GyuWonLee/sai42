package a509.sai42.auth.verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.auth.session.RefreshCookies;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import jakarta.servlet.http.Cookie;

/**
 * 로그인 전 비밀번호 재설정(API 6.19B). 시험 설정은 메일 대신 발급 응답에 코드(devCode)를 담는다.
 * 보낼 계정이 없으면 devCode가 비어 있어 "메일을 보내지 않음"을 확인할 수 있다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class PasswordResetApiTest {

	private static final String BASE = "/api/v1/auth/password-resets";
	private static final String OLD_PASSWORD = "oldPass1!";
	private static final String NEW_PASSWORD = "newPass2@";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 활성_계정은_코드로_비밀번호를_바꾸고_옛_비밀번호와_기존_세션은_더_못_쓴다() throws Exception {
		String email = activeUser();
		Cookie session = refreshCookie(login(email, OLD_PASSWORD).andExpect(status().isOk()).andReturn());
		Issued issued = request(email);
		assertThat(issued.devCode()).matches("^[0-9]{6}$");

		complete(issued, email, issued.devCode(), NEW_PASSWORD).andExpect(status().isNoContent());

		login(email, NEW_PASSWORD).andExpect(status().isOk());
		login(email, OLD_PASSWORD).andExpect(status().isUnauthorized());
		mockMvc.perform(post("/api/v1/auth/token/refresh").cookie(session)).andExpect(status().isUnauthorized());
		// 코드는 한 번만 쓴다
		complete(issued, email, issued.devCode(), "otherPass3#").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_EXPIRED"));
	}

	@Test
	void 없는_계정과_정지_계정도_같은_응답이고_메일은_보내지_않는다() throws Exception {
		String suspended = activeUser();
		jdbc.update("UPDATE users SET account_status = 'SUSPENDED' WHERE email_normalized = ?", suspended);

		for (String email : new String[] {"nobody-" + UUID.randomUUID() + "@sai42.kr", suspended}) {
			mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(emailBody(email)))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.data.challengeId").isString())
				.andExpect(jsonPath("$.data.codeExpiresAt").isString())
				.andExpect(jsonPath("$.data.resendAvailableAt").isString())
				.andExpect(jsonPath("$.data.devCode").doesNotExist());
		}
	}

	@Test
	void 정책_위반은_코드_시도로_세지_않고_틀린_코드는_다섯_번째에_잠긴다() throws Exception {
		String email = activeUser();
		Issued issued = request(email);

		complete(issued, email, issued.devCode(), "short").andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("PASSWORD_POLICY_VIOLATION"));
		assertThat(failureCount(issued)).isZero();

		String wrong = issued.devCode().equals("000000") ? "111111" : "000000";
		for (int i = 0; i < 4; i++) {
			complete(issued, email, wrong, NEW_PASSWORD).andExpect(status().isUnprocessableContent())
				.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_CODE_INVALID"));
		}
		complete(issued, email, wrong, NEW_PASSWORD).andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_LOCKED"));
		complete(issued, email, issued.devCode(), NEW_PASSWORD).andExpect(status().isConflict());
		login(email, OLD_PASSWORD).andExpect(status().isOk());
	}

	@Test
	void 재설정_코드로_가입_인증을_통과할_수_없고_다른_이메일로도_쓸_수_없다() throws Exception {
		String email = activeUser();
		Issued issued = request(email);

		mockMvc.perform(post("/api/v1/auth/email-verifications/" + issued.challengeId() + "/confirmations")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"code\":\"" + issued.devCode() + "\"}"))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_EXPIRED"));
		complete(issued, "other-" + UUID.randomUUID() + "@sai42.kr", issued.devCode(), NEW_PASSWORD)
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_EXPIRED"));
		login(email, OLD_PASSWORD).andExpect(status().isOk());
	}

	@Test
	void 코드를_받은_뒤_정지된_계정은_재설정되지_않는다() throws Exception {
		String email = activeUser();
		Issued issued = request(email);
		jdbc.update("UPDATE users SET account_status = 'SUSPENDED' WHERE email_normalized = ?", email);

		complete(issued, email, issued.devCode(), NEW_PASSWORD).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_EXPIRED"));
	}

	@Test
	void 바로_재발송하면_429이고_로그인_없이_부를_수_있다() throws Exception {
		String email = activeUser();
		Issued issued = request(email);

		mockMvc.perform(post(BASE + "/" + issued.challengeId() + "/resends").contentType(MediaType.APPLICATION_JSON)
				.content(emailBody(email)))
			.andExpect(status().isTooManyRequests());
	}

	private String activeUser() {
		String email = "reset-" + UUID.randomUUID() + "@sai42.kr";
		users.save(User.signUp(email, "홍길동", passwordEncoder.encode(OLD_PASSWORD), Instant.now()));
		return email;
	}

	private Issued request(String email) throws Exception {
		MvcResult result = mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content(emailBody(email)))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.devCode").value(matchesPattern("^[0-9]{6}$")))
			.andReturn();
		String body = result.getResponse().getContentAsString();
		return new Issued(JsonPath.read(body, "$.data.challengeId"), JsonPath.read(body, "$.data.devCode"));
	}

	private ResultActions complete(Issued issued, String email, String code, String newPassword) throws Exception {
		return mockMvc.perform(post(BASE + "/" + issued.challengeId() + "/completions")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"" + email + "\",\"code\":\"" + code + "\",\"newPassword\":\"" + newPassword + "\"}"));
	}

	private ResultActions login(String email, String password) throws Exception {
		return mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"));
	}

	private int failureCount(Issued issued) {
		return jdbc.queryForObject("SELECT failure_count FROM email_verification_challenges WHERE id = ?::uuid",
			Integer.class, issued.challengeId());
	}

	private static Cookie refreshCookie(MvcResult result) {
		Cookie cookie = result.getResponse().getCookie(RefreshCookies.NAME);
		assertThat(cookie).isNotNull();
		return new Cookie(RefreshCookies.NAME, cookie.getValue());
	}

	private static String emailBody(String email) {
		return "{\"email\":\"" + email + "\"}";
	}

	private record Issued(String challengeId, String devCode) {
	}
}
