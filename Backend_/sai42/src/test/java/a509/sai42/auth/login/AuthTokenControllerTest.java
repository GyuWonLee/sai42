package a509.sai42.auth.login;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.auth.session.RefreshCookies;
import a509.sai42.auth.session.RefreshToken;
import a509.sai42.common.security.JwtProperties;
import a509.sai42.common.security.JwtTokenProvider;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import jakarta.servlet.http.Cookie;

/**
 * 로그인·토큰 재발급·로그아웃(API 명세 6.21): 단일 실패 코드, refresh 쿠키 속성, 회전·재사용 감지, 로그아웃 멱등.
 */
@IntegrationTest
@AutoConfigureMockMvc
class AuthTokenControllerTest {

	private static final String PASSWORD = "Sai42pass!";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JwtDecoder jwtDecoder;

	@Autowired
	JwtEncoder jwtEncoder;

	@Autowired
	JwtProperties jwtProperties;

	private String email;
	private UUID userId;

	@BeforeEach
	void setUp() {
		email = "user-" + UUID.randomUUID() + "@sai42.co.kr";
		userId = users.save(User.signUp(email, "홍길동", passwordEncoder.encode(PASSWORD), Instant.now())).getId();
	}

	// 로그인

	@Test
	void 로그인하면_access_토큰과_refresh_쿠키를_받는다() throws Exception {
		MvcResult result = login(email.toUpperCase(), PASSWORD)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.accessToken").isString())
			.andExpect(jsonPath("$.data.accessTokenExpiresAt").isString())
			.andExpect(jsonPath("$.data.user.userId").value(userId.toString()))
			.andExpect(jsonPath("$.data.user.companyId").doesNotExist())
			.andExpect(jsonPath("$.data.user.serviceRole").value("USER"))
			.andExpect(jsonPath("$.data.user.connectionStatus").value("UNLINKED"))
			.andExpect(jsonPath("$.data.user.displayStatus").value("기업 연결 필요"))
			.andExpect(header().string(HttpHeaders.SET_COOKIE, containsString(RefreshCookies.NAME + "=v1.")))
			.andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")))
			.andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Path=/api/v1/auth")))
			.andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("SameSite=Lax")))
			.andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=1209")))
			.andReturn();

		RefreshToken refresh = RefreshToken.parse(refreshCookie(result).getValue()).orElseThrow();
		Jwt access = jwtDecoder.decode(JsonPath.read(result.getResponse().getContentAsString(), "$.data.accessToken"));
		assertThat(access.getSubject()).isEqualTo(userId.toString());
		assertThat(access.getClaimAsString("sid")).isEqualTo(refresh.sessionId());
		assertThat(jdbc.queryForObject("SELECT last_login_at FROM users WHERE id = ?", Object.class, userId))
			.isNotNull();
	}

	@Test
	void 비밀번호_불일치_없는_계정_정지_계정은_모두_같은_401이다() throws Exception {
		String wrongPassword = login(email, "Wrong123!").andExpect(status().isUnauthorized())
			.andReturn().getResponse().getContentAsString();
		String unknown = login("nobody-" + UUID.randomUUID() + "@sai42.co.kr", PASSWORD)
			.andExpect(status().isUnauthorized()).andReturn().getResponse().getContentAsString();
		jdbc.update("UPDATE users SET account_status = 'SUSPENDED' WHERE id = ?", userId);
		String suspended = login(email, PASSWORD).andExpect(status().isUnauthorized())
			.andReturn().getResponse().getContentAsString();

		for (String body : new String[] {wrongPassword, unknown, suspended}) {
			assertThat((String)JsonPath.read(body, "$.error.code")).isEqualTo("LOGIN_FAILED");
			assertThat((String)JsonPath.read(body, "$.error.message"))
				.isEqualTo(JsonPath.read(wrongPassword, "$.error.message"));
		}
	}

	@Test
	void 로그인_실패에는_refresh_쿠키를_주지_않는다() throws Exception {
		login(email, "Wrong123!").andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
	}

	// 토큰 재발급

	@Test
	void refresh_쿠키로_새_access와_새_refresh를_받는다() throws Exception {
		Cookie first = refreshCookie(login(email, PASSWORD).andReturn());

		MvcResult refreshed = refresh(first)
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.accessToken").isString())
			.andExpect(jsonPath("$.data.accessTokenExpiresAt").isString())
			.andReturn();

		Cookie second = refreshCookie(refreshed);
		assertThat(second.getValue()).isNotEqualTo(first.getValue());
		refresh(second).andExpect(status().isOk());
	}

	@Test
	void 두_단계_이전_refresh가_다시_오면_401이고_세션이_폐기되어_새_refresh도_못_쓴다() throws Exception {
		Cookie first = refreshCookie(login(email, PASSWORD).andReturn());
		Cookie second = refreshCookie(refresh(first).andReturn());
		Cookie third = refreshCookie(refresh(second).andReturn());

		refresh(first)
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("REFRESH_TOKEN_INVALID"))
			.andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));
		refresh(third).andExpect(status().isUnauthorized());
	}

	@Test
	void 유예_안에_직전_refresh가_다시_오면_같은_refresh_쿠키와_새_access를_준다() throws Exception {
		Cookie first = refreshCookie(login(email, PASSWORD).andReturn());
		MvcResult rotated = refresh(first).andExpect(status().isOk()).andReturn();
		Cookie second = refreshCookie(rotated);

		// 다른 탭이 같은 직전 쿠키로 거의 동시에 갱신했다
		MvcResult again = refresh(first).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.accessToken").isNotEmpty()).andReturn();

		assertThat(refreshCookie(again).getValue()).isEqualTo(second.getValue());
		refresh(second).andExpect(status().isOk());
	}

	@Test
	void 쿠키가_없거나_형식이_틀리면_401이다() throws Exception {
		mockMvc.perform(post("/api/v1/auth/token/refresh"))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("REFRESH_TOKEN_INVALID"));
		refresh(new Cookie(RefreshCookies.NAME, "garbage"))
			.andExpect(status().isUnauthorized())
			.andExpect(jsonPath("$.error.code").value("REFRESH_TOKEN_INVALID"));
	}

	@Test
	void 정지된_계정은_refresh가_거절되고_세션이_정리된다() throws Exception {
		Cookie cookie = refreshCookie(login(email, PASSWORD).andReturn());
		jdbc.update("UPDATE users SET account_status = 'SUSPENDED' WHERE id = ?", userId);

		refresh(cookie).andExpect(status().isUnauthorized());

		jdbc.update("UPDATE users SET account_status = 'ACTIVE' WHERE id = ?", userId);
		// 세션이 이미 정리되어 계정이 다시 활성이어도 같은 refresh는 쓸 수 없다
		refresh(cookie).andExpect(status().isUnauthorized());
	}

	// 로그아웃

	@Test
	void 로그아웃하면_refresh를_못_쓰고_쿠키를_지운다() throws Exception {
		MvcResult loggedIn = login(email, PASSWORD).andReturn();
		Cookie cookie = refreshCookie(loggedIn);
		String accessToken = JsonPath.read(loggedIn.getResponse().getContentAsString(), "$.data.accessToken");

		mockMvc.perform(post("/api/v1/auth/logout").cookie(cookie))
			.andExpect(status().isNoContent())
			.andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")));

		refresh(cookie).andExpect(status().isUnauthorized());
		// 이미 발급된 access는 만료(최대 15분)까지 유효하다(API 6.21)
		mockMvc.perform(get("/api/v1/auth/no-such-endpoint").header("Authorization", "Bearer " + accessToken))
			.andExpect(status().isNotFound());
	}

	@Test
	void 쿠키가_없거나_세션이_이미_없어도_로그아웃은_204다() throws Exception {
		mockMvc.perform(post("/api/v1/auth/logout")).andExpect(status().isNoContent());
		Cookie cookie = refreshCookie(login(email, PASSWORD).andReturn());
		mockMvc.perform(post("/api/v1/auth/logout").cookie(cookie)).andExpect(status().isNoContent());
		mockMvc.perform(post("/api/v1/auth/logout").cookie(cookie)).andExpect(status().isNoContent());
	}

	// 같은 브라우저 재로그인(이전 세션 정리)

	@Test
	void 같은_브라우저에서_다시_로그인하면_이전_세션을_지운다() throws Exception {
		Cookie first = refreshCookie(login(email, PASSWORD).andReturn());

		Cookie second = refreshCookie(login(email, PASSWORD, first).andExpect(status().isOk()).andReturn());

		assertThat(second.getValue()).isNotEqualTo(first.getValue());
		refresh(first).andExpect(status().isUnauthorized());
		refresh(second).andExpect(status().isOk());
	}

	@Test
	void 한_브라우저가_여러_번_다시_로그인해도_다른_기기_세션은_밀려나지_않는다() throws Exception {
		Cookie otherDevice = refreshCookie(login(email, PASSWORD).andReturn());

		// 세션 한도(5)보다 많이 다시 로그인한다. 이전 세션을 먼저 지우므로 이 브라우저는 세션 하나만 쓴다
		Cookie browser = refreshCookie(login(email, PASSWORD).andReturn());
		for (int i = 0; i < 6; i++) {
			browser = refreshCookie(login(email, PASSWORD, browser).andExpect(status().isOk()).andReturn());
		}

		refresh(otherDevice).andExpect(status().isOk());
		refresh(browser).andExpect(status().isOk());
	}

	@Test
	void 로그인에_실패하면_이전_세션을_지우지_않는다() throws Exception {
		Cookie first = refreshCookie(login(email, PASSWORD).andReturn());

		login(email, "Wrong123!", first).andExpect(status().isUnauthorized());

		refresh(first).andExpect(status().isOk());
	}

	@Test
	void 다른_계정으로_로그인하면_그_브라우저의_이전_계정_세션을_지운다() throws Exception {
		Cookie previousAccount = refreshCookie(login(email, PASSWORD).andReturn());
		String otherEmail = "other-" + UUID.randomUUID() + "@sai42.co.kr";
		users.save(User.signUp(otherEmail, "김철수", passwordEncoder.encode(PASSWORD), Instant.now()));

		login(otherEmail, PASSWORD, previousAccount).andExpect(status().isOk());

		refresh(previousAccount).andExpect(status().isUnauthorized());
	}

	@Test
	void 형식이_틀린_쿠키가_있어도_로그인한다() throws Exception {
		login(email, PASSWORD, new Cookie(RefreshCookies.NAME, "garbage")).andExpect(status().isOk());
	}

	// 만료된 access 헤더가 붙은 공개 인증 요청(FE가 메모리의 access를 그대로 붙여 보낸다)

	@Test
	void 만료된_access_헤더가_붙어도_refresh는_쿠키로_판단한다() throws Exception {
		Cookie cookie = refreshCookie(login(email, PASSWORD).andReturn());

		mockMvc.perform(post("/api/v1/auth/token/refresh").cookie(cookie)
				.header(HttpHeaders.AUTHORIZATION, "Bearer " + expiredAccessToken()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.accessToken").isString());
	}

	@Test
	void 만료된_access_헤더가_붙어도_로그인과_로그아웃은_된다() throws Exception {
		String expired = "Bearer " + expiredAccessToken();

		MvcResult loggedIn = mockMvc.perform(loginRequest(email, PASSWORD).header(HttpHeaders.AUTHORIZATION, expired))
			.andExpect(status().isOk())
			.andReturn();
		Cookie cookie = refreshCookie(loggedIn);

		mockMvc.perform(post("/api/v1/auth/logout").cookie(cookie).header(HttpHeaders.AUTHORIZATION, expired))
			.andExpect(status().isNoContent());
		refresh(cookie).andExpect(status().isUnauthorized());
	}

	// 로그아웃 원인 로그

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void refresh_거절_이유와_이전_세션_정리를_로그로_남기고_토큰_값은_남기지_않는다(CapturedOutput output) throws Exception {
		mockMvc.perform(post("/api/v1/auth/token/refresh")).andExpect(status().isUnauthorized());
		refresh(new Cookie(RefreshCookies.NAME, "garbage")).andExpect(status().isUnauthorized());
		Cookie first = refreshCookie(login(email, PASSWORD).andReturn());
		Cookie second = refreshCookie(login(email, PASSWORD, first).andReturn());
		refresh(first).andExpect(status().isUnauthorized());

		RefreshToken previous = RefreshToken.parse(first.getValue()).orElseThrow();
		String sid = previous.sessionId().substring(0, 8);
		assertThat(output.getOut())
			.contains("refresh 거절 reason=COOKIE_MISSING")
			.contains("refresh 거절 reason=COOKIE_MALFORMED")
			.contains("로그인 전 같은 브라우저의 이전 세션 정리 userId=" + userId + " previousUserId=" + userId + " sid=" + sid)
			.contains("refresh 거절 reason=SESSION_NOT_FOUND userId=" + userId + " sid=" + sid)
			.doesNotContain(first.getValue())
			.doesNotContain(second.getValue())
			.doesNotContain(previous.sessionId());
	}

	private ResultActions login(String loginEmail, String password) throws Exception {
		return mockMvc.perform(loginRequest(loginEmail, password));
	}

	// 이 브라우저가 이미 가진 refresh 쿠키와 함께 로그인한다
	private ResultActions login(String loginEmail, String password, Cookie browserCookie) throws Exception {
		return mockMvc.perform(loginRequest(loginEmail, password).cookie(browserCookie));
	}

	private static MockHttpServletRequestBuilder loginRequest(String loginEmail, String password) {
		return post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
			.content("{\"email\":\"" + loginEmail + "\",\"password\":\"" + password + "\"}");
	}

	private ResultActions refresh(Cookie cookie) throws Exception {
		return mockMvc.perform(post("/api/v1/auth/token/refresh").cookie(cookie));
	}

	// 한 시간 전에 발급해 이미 만료된 access 토큰
	private String expiredAccessToken() {
		Clock past = Clock.fixed(Instant.now().minus(Duration.ofHours(1)), ZoneOffset.UTC);
		return new JwtTokenProvider(jwtEncoder, jwtProperties, past).issueAccessToken(userId, "sid-1", "g1").value();
	}

	private static Cookie refreshCookie(MvcResult result) {
		Cookie cookie = result.getResponse().getCookie(RefreshCookies.NAME);
		assertThat(cookie).isNotNull();
		return new Cookie(RefreshCookies.NAME, cookie.getValue());
	}
}
