package a509.sai42.integration.support;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;

import a509.sai42.common.logging.SensitiveDataMasker;

/**
 * 외부 HTTP 호출 공통 설정. 각 클라이언트는 주입받은 RestClient.Builder로 RestClient를 만든다.
 * 기본 타임아웃과 마스킹 로그·요청 ID 전달이 자동으로 적용된다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(HttpClientConfig.HttpClientProperties.class)
public class HttpClientConfig {

	@Bean
	RestClientCustomizer commonRestClientCustomizer(HttpClientProperties properties, SensitiveDataMasker masker) {
		return builder -> {
			HttpClient httpClient = HttpClient.newBuilder()
				.connectTimeout(properties.connectTimeout())
				.followRedirects(HttpClient.Redirect.NORMAL)
				.build();
			JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
			requestFactory.setReadTimeout(properties.readTimeout());
			builder.requestFactory(requestFactory)
				.requestInterceptor(new ExternalCallLoggingInterceptor(masker));
		};
	}

	@ConfigurationProperties(prefix = "sai42.http-client")
	record HttpClientProperties(Duration connectTimeout, Duration readTimeout) {

		HttpClientProperties {
			connectTimeout = connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout;
			readTimeout = readTimeout == null ? Duration.ofSeconds(10) : readTimeout;
		}
	}
}
