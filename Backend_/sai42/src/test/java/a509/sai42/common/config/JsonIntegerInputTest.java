package a509.sai42.common.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.json.JsonMapper;

/**
 * 요청 본문의 정수 칸에 소수가 오면 잘라 받지 않고 거절한다(spring.jackson.deserialization.accept-float-as-int=false).
 */
@IntegrationTest
@AutoConfigureMockMvc
class JsonIntegerInputTest {

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	record Numbers(Long version, Integer days, int count, BigDecimal rate, String text) {
	}

	@Test
	void 정수_칸에_소수가_오면_읽지_않는다() {
		for (String body : new String[] {"{\"version\":0.9}", "{\"version\":3.0}", "{\"days\":30.9}", "{\"count\":1.5}"}) {
			assertThatThrownBy(() -> jsonMapper.readValue(body, Numbers.class)).as(body)
				.isInstanceOf(tools.jackson.core.JacksonException.class);
		}
	}

	@Test
	void 정수는_그대로_읽고_소수_칸과_문자열은_영향이_없다() {
		Numbers numbers = jsonMapper.readValue(
			"{\"version\":3,\"days\":30,\"count\":2,\"rate\":12.5,\"text\":\"0.9\"}", Numbers.class);

		assertThat(numbers).isEqualTo(new Numbers(3L, 30, 2, new BigDecimal("12.5"), "0.9"));
	}

	@Test
	void API_본문의_version이_소수면_400_INVALID_REQUEST다() throws Exception {
		UUID userId = users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();

		decide(userId, "{\"decision\":\"APPROVE\",\"version\":0.9}")
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
		// 정수면 본문은 읽히고 그다음 단계(기업 권한 확인)에서 막힌다
		decide(userId, "{\"decision\":\"APPROVE\",\"version\":0}").andExpect(status().isForbidden());
	}

	private ResultActions decide(UUID userId, String body) throws Exception {
		return mockMvc.perform(patch("/api/v1/companies/{companyId}/join-requests/{requestId}", UUID.randomUUID(),
			UUID.randomUUID()).header(DevAuthenticationFilter.HEADER, userId.toString())
			.contentType(MediaType.APPLICATION_JSON).content(body));
	}
}
