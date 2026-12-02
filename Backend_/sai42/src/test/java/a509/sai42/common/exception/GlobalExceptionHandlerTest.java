package a509.sai42.common.exception;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.logging.RequestIdContext;
import a509.sai42.common.logging.RequestIdFilter;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.ApiWarning;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;

class GlobalExceptionHandlerTest {

	private static final String REQUEST_ID_PATTERN = "^req_[0-9A-HJKMNP-TV-Z]{26}$";

	MockMvc mockMvc;

	@BeforeEach
	void setUp() {
		mockMvc = MockMvcBuilders.standaloneSetup(new SampleController())
			.setControllerAdvice(new GlobalExceptionHandler())
			.addFilters(new RequestIdFilter())
			.build();
	}

	@Test
	void 성공_응답은_data_warnings_meta를_담는다() throws Exception {
		MvcResult result = mockMvc.perform(get("/sample/ok"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.success").value(true))
			.andExpect(jsonPath("$.data.name").value("사이42"))
			.andExpect(jsonPath("$.warnings[0].code").value("REANALYSIS_PENDING"))
			.andExpect(jsonPath("$.error").doesNotExist())
			.andExpect(jsonPath("$.meta.requestId").value(matchesPattern(REQUEST_ID_PATTERN)))
			.andReturn();

		String headerRequestId = result.getResponse().getHeader(RequestIdContext.HEADER);
		assertThat(result.getResponse().getContentAsString()).contains(headerRequestId);
	}

	@Test
	void 업무_예외는_오류_코드와_상태로_변환된다() throws Exception {
		mockMvc.perform(get("/sample/business"))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.success").value(false))
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"))
			.andExpect(jsonPath("$.error.retryable").value(false))
			.andExpect(jsonPath("$.error.fieldErrors").isArray())
			.andExpect(jsonPath("$.data").doesNotExist())
			.andExpect(jsonPath("$.meta.requestId").value(matchesPattern(REQUEST_ID_PATTERN)));
	}

	@Test
	void 입력_검증_실패는_422와_fieldErrors로_변환된다() throws Exception {
		mockMvc.perform(post("/sample/validate")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"name\":\" \"}"))
			.andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("name"));
	}

	@Test
	void 호출_제한_초과는_429와_올림한_Retry_After_초를_보낸다() throws Exception {
		mockMvc.perform(get("/sample/rate-limited"))
			.andExpect(status().isTooManyRequests())
			.andExpect(header().string(HttpHeaders.RETRY_AFTER, "43"))
			.andExpect(jsonPath("$.error.code").value("TOO_MANY_REQUESTS"))
			.andExpect(jsonPath("$.error.retryable").value(true));
	}

	@Test
	void Retry_After는_최소_1초다() {
		assertThat(new RateLimitExceededException(Duration.ZERO).retryAfterSeconds()).isEqualTo(1);
		assertThat(new RateLimitExceededException(Duration.ofMillis(1)).retryAfterSeconds()).isEqualTo(1);
		assertThat(new RateLimitExceededException(Duration.ofSeconds(60)).retryAfterSeconds()).isEqualTo(60);
	}

	@Test
	void JSON_파싱_실패는_400이다() throws Exception {
		mockMvc.perform(post("/sample/validate")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{broken"))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
	}

	@Test
	void 예상하지_못한_예외는_내부_메시지를_노출하지_않는다() throws Exception {
		mockMvc.perform(get("/sample/unexpected"))
			.andExpect(status().isInternalServerError())
			.andExpect(jsonPath("$.error.code").value("INTERNAL_SERVER_ERROR"))
			.andExpect(jsonPath("$.error.message").value(CommonErrorCode.INTERNAL_SERVER_ERROR.message()));
	}

	@Test
	void 형식이_맞는_요청_ID는_이어서_쓴다() throws Exception {
		String requestId = RequestIdContext.newRequestId();

		mockMvc.perform(get("/sample/ok").header(RequestIdContext.HEADER, requestId))
			.andExpect(header().string(RequestIdContext.HEADER, requestId))
			.andExpect(jsonPath("$.meta.requestId").value(requestId));
	}

	@Test
	void 형식이_틀린_요청_ID는_새로_만든다() throws Exception {
		mockMvc.perform(get("/sample/ok").header(RequestIdContext.HEADER, "injected\nvalue"))
			.andExpect(header().string(RequestIdContext.HEADER, matchesPattern(REQUEST_ID_PATTERN)));
	}

	@RestController
	static class SampleController {

		@GetMapping("/sample/ok")
		ApiResponse<SampleResponse> ok() {
			return ApiResponse.ok(new SampleResponse("사이42"),
				List.of(new ApiWarning("REANALYSIS_PENDING", "재분석 전달 대기 중")));
		}

		@GetMapping("/sample/business")
		ApiResponse<Void> business() {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
		}

		@GetMapping("/sample/rate-limited")
		ApiResponse<Void> rateLimited() {
			throw new RateLimitExceededException(Duration.ofMillis(42_100));
		}

		@PostMapping("/sample/validate")
		ApiResponse<SampleResponse> validate(@Valid @RequestBody SampleRequest request) {
			return ApiResponse.ok(new SampleResponse(request.name()));
		}

		@GetMapping("/sample/unexpected")
		ApiResponse<Void> unexpected() {
			throw new IllegalStateException("내부 구현 정보");
		}
	}

	record SampleRequest(@NotBlank String name) {
	}

	record SampleResponse(String name) {
	}
}
