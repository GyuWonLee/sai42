package a509.sai42.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;

import a509.sai42.common.ratelimit.RateLimitWindows;
import a509.sai42.support.TestcontainersConfiguration;

/**
 * 실제 Tomcat에서 신뢰 프록시(Nginx, 내부망)가 붙인 X-Forwarded-For를 클라이언트 IP로 쓰는지 확인한다
 * (server.forward-headers-strategy=native). 테스트 요청은 127.0.0.1(내부 프록시 범위)에서 오므로 Nginx 경유와 같다.
 * 외부(공인 IP)에서 직접 보낸 X-Forwarded-For를 무시하는 것은 Tomcat RemoteIpValve의 내부 프록시 판정에 따른다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
class ClientIpForwardingTest {

	@LocalServerPort
	int port;

	private final HttpClient http = HttpClient.newHttpClient();

	@Test
	void 프록시가_전달한_IP별로_호출_제한을_센다() throws Exception {
		String forwardedIp = "203.0.113." + ThreadLocalRandom.current().nextInt(1, 255);
		// 고정 1시간 윈도: 반복 도중 경계를 넘으면 새 윈도에서 다시 센다
		RateLimitWindows.awaitRoom(Duration.ofHours(1), Duration.ofMinutes(1));
		for (int i = 0; i < 30; i++) {
			assertThat(issue(forwardedIp)).isEqualTo(201);
		}

		assertThat(issue(forwardedIp)).isEqualTo(429);
		// 같은 연결(127.0.0.1)이라도 전달된 IP가 다르면 다른 카운터다
		assertThat(issue("198.51.100." + ThreadLocalRandom.current().nextInt(1, 255))).isEqualTo(201);
	}

	private int issue(String forwardedFor) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/auth/email-verifications"))
			.header("Content-Type", "application/json")
			.header("X-Forwarded-For", forwardedFor)
			.POST(HttpRequest.BodyPublishers.ofString("{\"email\":\"fwd-" + UUID.randomUUID() + "@sai42.co.kr\"}"))
			.build();
		return http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
	}
}
