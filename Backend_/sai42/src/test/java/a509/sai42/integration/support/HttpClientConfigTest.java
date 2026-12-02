package a509.sai42.integration.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import a509.sai42.common.logging.MdcKeys;
import a509.sai42.integration.support.ApiCallOutcome.Failure;
import a509.sai42.integration.support.ApiCallOutcome.FailureType;
import a509.sai42.support.IntegrationTest;

@IntegrationTest
class HttpClientConfigTest {

	@Autowired
	RestClient.Builder restClientBuilder;

	@Autowired
	ExternalApiFailures externalApiFailures;

	@AfterEach
	void tearDown() {
		MDC.clear();
	}

	@Test
	void 공통_RestClient는_현재_요청_ID를_전달한다() {
		MDC.put(MdcKeys.REQUEST_ID, "req_01M5VG4NDBYZGWFB6BCZERAWPF");
		RestClient.Builder builder = restClientBuilder.clone();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo("https://example.test/status?serviceKey=secret"))
			.andExpect(header("X-Request-Id", "req_01M5VG4NDBYZGWFB6BCZERAWPF"))
			.andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

		builder.build().get().uri("https://example.test/status?serviceKey=secret").retrieve().toBodilessEntity();

		server.verify();
	}

	@Test
	void HTTP_오류는_HTTP_ERROR로_분류하고_메시지의_인증키를_가린다() {
		RestClient.Builder builder = restClientBuilder.clone();
		MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
		server.expect(requestTo("https://example.test/status?serviceKey=secret"))
			.andRespond(withServerError().body("error for serviceKey=secret"));

		assertThatThrownBy(() -> builder.build().get().uri("https://example.test/status?serviceKey=secret")
			.retrieve().toBodilessEntity())
			.isInstanceOfSatisfying(RestClientException.class, e -> {
				Failure failure = externalApiFailures.toFailure(e);
				assertThat(failure.type()).isEqualTo(FailureType.HTTP_ERROR);
				assertThat(failure.httpStatus()).isEqualTo(500);
				assertThat(failure.errorMessage()).doesNotContain("secret");
			});
	}
}
