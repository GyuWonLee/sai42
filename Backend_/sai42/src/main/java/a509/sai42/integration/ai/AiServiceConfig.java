package a509.sai42.integration.ai;

import java.net.http.HttpClient;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import a509.sai42.integration.ai.extraction.CompanyExtractionApiClient;
import a509.sai42.integration.ai.gms.GmsResponsesClient;
import a509.sai42.integration.ai.index.DocumentIndexApiClient;
import a509.sai42.integration.ai.index.DocumentSearchApiClient;
import a509.sai42.integration.ai.parse.DocumentParseApiClient;
import a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 내부 API(문서 파싱·기업 값 추출·검색 색인)와 GMS 호출기. 주소·키가 비어 있으면 빈을 만들지 않는다(로컬·테스트는 AI 서버 없이 뜬다).
 * 공통 RestClient.Builder(마스킹 로그·요청 ID)에 호출별 읽기 타임아웃만 덮어쓴다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({AiServiceConfig.AiServiceProperties.class, AiServiceConfig.GmsProperties.class})
public class AiServiceConfig {

	private static final Logger log = LoggerFactory.getLogger(AiServiceConfig.class);

	private static final String AI_ENABLED = "!'${sai42.ai-service.base-url:}'.isBlank()";
	private static final String GMS_ENABLED = "!'${sai42.gms.api-key:}'.isBlank()";

	// 연결 풀을 같이 쓰도록 HttpClient는 하나만 만들고, 읽기 타임아웃은 호출처별 요청 팩토리에 둔다(ExternalLookupConfig와 같은 방식).
	// 리다이렉트는 따라가지 않는다: AI·GMS 호출은 POST라 307/308을 따라가면 같은 본문(유료 호출 포함)을 다른 주소로 다시 보낸다
	private final HttpClient httpClient = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(5))
		.followRedirects(HttpClient.Redirect.NEVER)
		.build();

	@Bean
	@ConditionalOnExpression(AI_ENABLED)
	DocumentParseApiClient documentParseApiClient(RestClient.Builder builder, AiServiceProperties properties,
		JsonMapper jsonMapper) {
		// 주소만 있고 토큰이 비면 클라이언트는 만들어지지만 AI가 인증 오류로 거절한다. 운영에서 누락을 바로 알 수 있게 남긴다
		if (properties.token() == null || properties.token().isBlank()) {
			log.warn("AI 서비스 주소는 있는데 토큰(AI_SERVICE_TOKEN)이 비어 있습니다. AI 호출이 인증 오류로 거절될 수 있습니다.");
		}
		return new DocumentParseApiClient(restClient(builder, properties.baseUrl(), properties.readTimeout()),
			properties.token(), jsonMapper);
	}

	/** 공고 구조화 후처리(BE2 구조화 실행기). 호출하는 실행기가 붙기 전까지는 쓰는 곳이 없다. */
	@Bean
	@ConditionalOnExpression(AI_ENABLED)
	StructuringPostprocessApiClient structuringPostprocessApiClient(RestClient.Builder builder,
		AiServiceProperties properties, JsonMapper jsonMapper) {
		return new StructuringPostprocessApiClient(restClient(builder, properties.baseUrl(), properties.readTimeout()),
			properties.token(), jsonMapper);
	}

	@Bean
	@ConditionalOnExpression(AI_ENABLED)
	CompanyExtractionApiClient companyExtractionApiClient(RestClient.Builder builder, AiServiceProperties properties,
		JsonMapper jsonMapper) {
		return new CompanyExtractionApiClient(restClient(builder, properties.baseUrl(), properties.readTimeout()),
			properties.token(), jsonMapper);
	}

	@Bean
	@ConditionalOnExpression(AI_ENABLED)
	DocumentIndexApiClient documentIndexApiClient(RestClient.Builder builder, AiServiceProperties properties,
		JsonMapper jsonMapper) {
		return new DocumentIndexApiClient(restClient(builder, properties.baseUrl(), properties.readTimeout()),
			properties.token(), jsonMapper);
	}

	@Bean
	@ConditionalOnExpression(AI_ENABLED)
	DocumentSearchApiClient documentSearchApiClient(RestClient.Builder builder, AiServiceProperties properties,
		JsonMapper jsonMapper) {
		return new DocumentSearchApiClient(restClient(builder, properties.baseUrl(), properties.readTimeout()),
            properties.token(), jsonMapper,restClient(builder, properties.baseUrl(),Duration.ofSeconds(90)));
	}

	@Bean
	@ConditionalOnExpression(GMS_ENABLED)
	GmsResponsesClient gmsResponsesClient(RestClient.Builder builder, GmsProperties properties, JsonMapper jsonMapper) {
		return new GmsResponsesClient(restClient(builder, properties.baseUrl(), properties.readTimeout()),
			properties.apiKey(), jsonMapper);
	}

	private RestClient restClient(RestClient.Builder builder, String baseUrl, Duration readTimeout) {
		JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
		factory.setReadTimeout(readTimeout);
		return builder.clone().baseUrl(baseUrl).requestFactory(factory).build();
	}

	/**
	 * @param baseUrl     AI 내부 API 기준 주소(AI_SERVICE_BASE_URL)
	 * @param token       내부 인증 Bearer 토큰(AI_SERVICE_TOKEN = AI 쪽 NOTICE_AI_INTERNAL_TOKEN)
	 * @param readTimeout 결과 봉투(수 MB)를 받는 호출까지 고려한 읽기 타임아웃. 기본 30초
	 */
	@ConfigurationProperties(prefix = "sai42.ai-service")
	public record AiServiceProperties(String baseUrl, String token, Duration readTimeout) {

		public AiServiceProperties {
			readTimeout = readTimeout == null ? Duration.ofSeconds(30) : readTimeout;
		}
	}

	/**
	 * @param apiKey      GMS 키(GMS_KEY)
	 * @param baseUrl     GMS OpenAI 호환 기준 주소(끝에 /v1 포함). 호출기는 그 아래 /responses를 부른다.
	 *                    문서 추출은 AI가 조립한 요청 본문의 모델을 그대로 쓴다
	 * @param readTimeout 모델 응답 대기(출력 4,000토큰 상한 기준). 기본 120초
	 */
	@ConfigurationProperties(prefix = "sai42.gms")
	public record GmsProperties(String apiKey, String baseUrl, Duration readTimeout) {

		public GmsProperties {
			readTimeout = readTimeout == null ? Duration.ofSeconds(120) : readTimeout;
		}
	}
}
