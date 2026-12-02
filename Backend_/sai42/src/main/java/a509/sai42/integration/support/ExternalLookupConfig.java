package a509.sai42.integration.support;

import java.net.http.HttpClient;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * 가입 중 동기로 부르는 외부 조회(국세청·금융위·나라장터) 설정.
 * 공통 RestClient.Builder(마스킹 로그·요청 ID)에 짧은 타임아웃만 덮어쓴다. 사용자가 응답을 기다리는 호출이라
 * 공통 기본값(연결 5초·읽기 10초)을 그대로 쓰면 출처 여러 곳을 차례로 부를 때 가입이 수십 초 걸릴 수 있다.
 * RestClient.Builder 빈을 따로 등록하면 Spring Boot 기본 빌더가 생성되지 않으므로 빌더를 만드는 팩토리로 둔다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(ExternalLookupConfig.ExternalLookupProperties.class)
public class ExternalLookupConfig {

	@Bean
	LookupRestClientFactory lookupRestClientFactory(RestClient.Builder commonBuilder,
		ExternalLookupProperties properties) {
		HttpClient httpClient = HttpClient.newBuilder()
			.connectTimeout(properties.lookup().connectTimeout())
			.followRedirects(HttpClient.Redirect.NORMAL)
			.build();
		return (baseUrl, readTimeout) -> {
			JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
			requestFactory.setReadTimeout(readTimeout);
			return commonBuilder.clone()
				.requestFactory(requestFactory)
				.uriBuilderFactory(LookupJson.valuesEncodingFactory(baseUrl))
				.build();
		};
	}

	/**
	 * 출처 기준 URL·읽기 타임아웃으로 RestClient를 만든다. 테스트는 MockRestServiceServer에 묶은 빌더로 바꿔 넣는다.
	 */
	@FunctionalInterface
	public interface LookupRestClientFactory {

		RestClient create(String baseUrl, Duration readTimeout);

		/**
		 * 테스트용: 주어진 빌더(요청 팩토리 그대로, 타임아웃 무시)로 만든다.
		 */
		static LookupRestClientFactory using(RestClient.Builder builder) {
			return (baseUrl, readTimeout) -> builder.clone()
				.uriBuilderFactory(LookupJson.valuesEncodingFactory(baseUrl))
				.build();
		}
	}

	/**
	 * @param openDataPortalServiceKey 공공데이터포털 일반 인증키(Decoding). 국세청·금융위·나라장터 공통
	 * @param ntisApiKey               NTIS 오픈 API 인증키. 비어 있으면 NTIS 수집기가 꺼진다
	 * @param kiprisApiKey             KIPRIS Plus 인증키. 비어 있으면 KIPRIS 수집기가 꺼진다
	 */
	@ConfigurationProperties(prefix = "sai42.external-api")
	public record ExternalLookupProperties(String openDataPortalServiceKey, Lookup lookup, String ntisApiKey,
										   String kiprisApiKey) {

		public ExternalLookupProperties {
			lookup = lookup == null ? new Lookup(null, null, null, null, null, null, null, null, null, null, null, null)
				: lookup;
		}
	}

	/**
	 * @param readTimeout    국세청·금융위 읽기 타임아웃(실측 1초 안팎)
	 * @param g2bReadTimeout 나라장터 읽기 타임아웃. 나라장터는 응답 편차가 커서(실측 0.1~9초, 2026-10-28) 따로 길게 둔다
	 * @param collectionReadTimeout 기업 프로필 수집 작업(사용자가 기다리지 않는 호출)의 읽기 타임아웃
	 * @param npsBaseUrl     국민연금 가입 사업장 조회(수집 작업 전용)
	 * @param g2bAwardBaseUrl 나라장터 낙찰 정보(ScsbidInfoService, 수집 작업 전용)
	 * @param g2bContractBaseUrl 나라장터 계약 정보(CntrctInfoService, 수집 작업 전용)
	 * @param ntisBaseUrl    NTIS 오픈 API(수집 작업 전용). 호출 서버 IP 등록이 필요하다
	 * @param kiprisBaseUrl  KIPRIS Plus 호스트(수집 작업 전용). 오퍼레이션별 경로는 클라이언트가 붙인다
	 */
	public record Lookup(Duration connectTimeout, Duration readTimeout, Duration g2bReadTimeout, String ntsBaseUrl,
						 String fscBaseUrl, String g2bVendorBaseUrl, Duration collectionReadTimeout,
						 String npsBaseUrl, String g2bAwardBaseUrl, String g2bContractBaseUrl, String ntisBaseUrl,
						 String kiprisBaseUrl) {

		public Lookup {
			connectTimeout = connectTimeout == null ? Duration.ofSeconds(2) : connectTimeout;
			readTimeout = readTimeout == null ? Duration.ofSeconds(3) : readTimeout;
			g2bReadTimeout = g2bReadTimeout == null ? Duration.ofSeconds(10) : g2bReadTimeout;
			collectionReadTimeout = collectionReadTimeout == null ? Duration.ofSeconds(10) : collectionReadTimeout;
		}
	}
}
