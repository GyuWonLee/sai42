package a509.sai42.auth.verification;

import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.support.IntegrationTest;

/**
 * 이메일 인증 API의 공개 경로·응답 형식·오류 상태(API 명세 6.1, 3.5).
 */
@IntegrationTest
@AutoConfigureMockMvc
class EmailVerificationControllerTest {

	private static final String BASE = "/api/v1/auth/email-verifications";

	@Autowired
	MockMvc mockMvc;

	@Test
	void 로그인_없이_발급하고_확인할_수_있다() throws Exception {
		String email = uniqueEmail();
		MvcResult issued = mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.challengeId").isString())
			.andExpect(jsonPath("$.data.codeExpiresAt").isString())
			.andExpect(jsonPath("$.data.resendAvailableAt").isString())
			.andExpect(jsonPath("$.data.devCode").value(matchesPattern("^[0-9]{6}$")))
			.andReturn();
		String body = issued.getResponse().getContentAsString();
		String challengeId = JsonPath.read(body, "$.data.challengeId");
		String code = JsonPath.read(body, "$.data.devCode");

		mockMvc.perform(post(BASE + "/" + challengeId + "/confirmations").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\",\"code\":\"" + code + "\"}"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.emailVerificationProof").isString())
			.andExpect(jsonPath("$.data.proofExpiresAt").isString());
	}

	@Test
	void 바로_재발송하면_429와_Retry_After를_보낸다() throws Exception {
		String email = uniqueEmail();
		MvcResult issued = mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"))
			.andReturn();
		String challengeId = JsonPath.read(issued.getResponse().getContentAsString(), "$.data.challengeId");

		mockMvc.perform(post(BASE + "/" + challengeId + "/resends").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + email + "\"}"))
			.andExpect(status().isTooManyRequests())
			.andExpect(header().exists(HttpHeaders.RETRY_AFTER))
			.andExpect(jsonPath("$.error.code").value("TOO_MANY_REQUESTS"));
	}

	@Test
	void 형식이_틀린_이메일과_코드는_422다() throws Exception {
		mockMvc.perform(post(BASE).contentType(MediaType.APPLICATION_JSON).content("{\"email\":\"not-an-email\"}"))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"));
		mockMvc.perform(post(BASE + "/" + UUID.randomUUID() + "/confirmations").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + uniqueEmail() + "\",\"code\":\"12ab\"}"))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("code"));
	}

	@Test
	void 없는_challenge_확인은_422_만료다() throws Exception {
		mockMvc.perform(post(BASE + "/" + UUID.randomUUID() + "/confirmations").contentType(MediaType.APPLICATION_JSON)
				.content("{\"email\":\"" + uniqueEmail() + "\",\"code\":\"123456\"}"))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("EMAIL_VERIFICATION_EXPIRED"));
	}

	private static String uniqueEmail() {
		return "user-" + UUID.randomUUID() + "@sai42.kr";
	}
}
