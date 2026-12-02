package a509.sai42.common.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import a509.sai42.support.IntegrationTest;

class OpenApiConfigTest {

	@Nested
	@IntegrationTest
	@AutoConfigureMockMvc
	@TestPropertySource(properties = {"springdoc.api-docs.enabled=true", "springdoc.swagger-ui.enabled=true"})
	class Enabled {

		@Autowired
		MockMvc mockMvc;

		@Test
		void local_dev처럼_켜면_로그인_없이_API_문서를_조회한다() throws Exception {
			mockMvc.perform(get("/v3/api-docs"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.info.title").value("사이42 백엔드 API"))
				.andExpect(jsonPath("$.components.securitySchemes.bearerAuth.scheme").value("bearer"));
		}
	}

	@Nested
	@IntegrationTest
	@AutoConfigureMockMvc
	class Disabled {

		@Autowired
		MockMvc mockMvc;

		@Test
		void prod처럼_끄면_API_문서_경로가_없다() throws Exception {
			mockMvc.perform(get("/v3/api-docs"))
				.andExpect(status().isNotFound());
		}
	}
}
