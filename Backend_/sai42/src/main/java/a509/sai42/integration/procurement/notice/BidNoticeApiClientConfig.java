package a509.sai42.integration.procurement.notice;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.DefaultUriBuilderFactory;

@Configuration
@EnableConfigurationProperties(BidNoticeApiProperties.class)
public class BidNoticeApiClientConfig {

	@Bean
	public RestClient bidNoticeRestClient(BidNoticeApiProperties properties) {
		return restClientBuilder(properties).build();
	}

	/**
	 * 단위 테스트가 같은 URI 인코딩 설정 위에 MockRestServiceServer를 연결할 수 있도록 builder 단계를 분리한다.
	 */
	static RestClient.Builder restClientBuilder(BidNoticeApiProperties properties) {
		SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
		requestFactory.setConnectTimeout(properties.connectTimeout());
		requestFactory.setReadTimeout(properties.readTimeout());

		// URI 변수 값만 엄격하게 인코딩한다. 서비스키에 '+', '/', '=' 가 섞여 있어도 그대로 전달되도록
		// 서비스키는 반드시 URI 변수로 넘긴다(BidNoticeApiClient 참고).
		DefaultUriBuilderFactory uriBuilderFactory = new DefaultUriBuilderFactory(properties.baseUrl());
		uriBuilderFactory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.VALUES_ONLY);

		return RestClient.builder()
				.uriBuilderFactory(uriBuilderFactory)
				.requestFactory(requestFactory);
	}
}
