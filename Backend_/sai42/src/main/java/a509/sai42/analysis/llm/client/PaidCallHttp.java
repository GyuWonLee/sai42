package a509.sai42.analysis.llm.client;

import java.time.Duration;
import java.util.Objects;

import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.HttpClientSettings;
import org.springframework.boot.http.client.HttpRedirects;
import org.springframework.http.client.ClientHttpRequestFactory;

/**
 * BE3 유료·AI POST 호출(GMS 채팅·1단계 추출, 9.6 AI 준비·후처리, 9.6 GMS)의 HTTP 연결 설정(11-11, BE2).
 * <p><b>리다이렉트를 따라가지 않는다.</b> 기본값(Boot 4: {@code FOLLOW_WHEN_POSSIBLE})이면 307·308 응답에 같은 본문을 다른 주소로
 * 다시 보낼 수 있다. 원장은 유료 요청을 한 번만 보내도록 지키는데, HTTP 클라이언트가 그 밖에서 재송신하면 그 보장이 깨진다.
 * 3xx 응답은 그대로 호출자에게 돌아가 실패(비200)로 처리된다. BE2 공용 AI 클라이언트도 해당 구현에서 같은 이유로 리다이렉트를 껐다.
 * <p><b>자동 재시도도 하지 않는다(11-12, 종단 시험에서 발견).</b> {@code detect()}는 클래스패스에 있는 Apache HttpClient 5(다른 의존성이
 * 끌어옴)를 고르는데, 그 기본 재시도 전략은 429·503 응답이면 POST도 같은 본문을 한 번 더 보낸다. 원장 밖 재송신이라 유료 GMS 호출이
 * 두 번 나갈 수 있었다. 응답 기반 재시도가 없는 JDK HttpClient로 고정한다(POST는 연결 실패에도 재시도하지 않는다).
 */
public final class PaidCallHttp {

	private PaidCallHttp() {
	}

	/** 연결·읽기 시간 제한과 "리다이렉트 따라가지 않음"을 건 설정. */
	public static HttpClientSettings settings(Duration connectTimeout, Duration readTimeout) {
		return HttpClientSettings.defaults().withRedirects(HttpRedirects.DONT_FOLLOW)
			.withConnectTimeout(Objects.requireNonNull(connectTimeout)).withReadTimeout(Objects.requireNonNull(readTimeout));
	}

	/** 자동 재시도가 없는 JDK HTTP 클라이언트로 위 설정의 요청 공장을 만든다. */
	public static ClientHttpRequestFactory requestFactory(Duration connectTimeout, Duration readTimeout) {
		// HTTP/1.1 고정: JDK 클라이언트는 http:// 주소에 HTTP/2 업그레이드(h2c) 헤더를 붙여 보낸다. 내부 AI 주소(9.6)가 평문 http일 수 있어
		// 업그레이드를 처리하지 못하는 서버와의 호환 문제를 피한다(https는 ALPN이라 영향 없음).
		return ClientHttpRequestFactoryBuilder.jdk()
			.withHttpClientCustomizer(builder -> builder.version(java.net.http.HttpClient.Version.HTTP_1_1))
			.build(settings(connectTimeout, readTimeout));
	}
}
