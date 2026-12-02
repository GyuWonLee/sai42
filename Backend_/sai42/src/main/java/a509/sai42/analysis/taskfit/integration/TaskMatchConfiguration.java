package a509.sai42.analysis.taskfit.integration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

import a509.sai42.analysis.llm.client.PaidCallHttp;
import a509.sai42.analysis.llm.config.LlmAssessmentProperties;

/**
 * 9.6 클라이언트 팩토리(11-11). {@code sai42.analysis.task-match.enabled}가 켜질 때만 만든다. 켜면 AI 주소·내부 토큰과 GMS 키가 있어야
 * 하고, 없으면 기동을 멈춘다. 클라이언트 자체는 분석 시도마다 원장 CALL에 묶어 만든다({@link TaskMatchClientFactory}).
 */
@Configuration
@EnableConfigurationProperties(TaskMatchProperties.class)
public class TaskMatchConfiguration {

	static final java.time.Duration CONNECT_LIMIT = java.time.Duration.ofSeconds(5);

	/** 연결 대기: 최대 5초, 전체 제한이 더 짧으면 그 값. */
	static java.time.Duration connectLimit(java.time.Duration total) {
		return total.compareTo(CONNECT_LIMIT) < 0 ? total : CONNECT_LIMIT;
	}

	@Bean
	@ConditionalOnProperty(name = "sai42.analysis.task-match.enabled", havingValue = "true")
	TaskMatchClientFactory taskMatchClientFactory(TaskMatchProperties properties, LlmAssessmentProperties llm, RestClient.Builder builder) {
		properties.requireConfigured();
		if (llm.apiKey() == null || llm.apiKey().isBlank() || llm.model() == null || llm.model().isBlank()) {
			throw new IllegalStateException("9.6 task match requires the GMS key and model");
		}
		// 인프라 11-11: 연결 대기는 최대 5초(전체 제한 안). 전체 제한은 RestTaskMatchAiEndpoint의 CallDeadline이 건다
		// AI 준비·후처리와 9.6 GMS 송신 모두 리다이렉트를 따라가지 않는다(같은 본문 재송신 방지, PaidCallHttp)
		var ai = builder.clone().requestFactory(PaidCallHttp.requestFactory(connectLimit(properties.timeout()), properties.timeout()))
			.baseUrl(properties.baseUrl()).build();
		var gms = builder.clone().requestFactory(PaidCallHttp.requestFactory(llm.timeout(), llm.timeout())).baseUrl(llm.baseUrl()).build();
		// 인프라 11-11: 호출 한 번의 제한은 연결·응답 수신을 포함한 전체 시간이다(연결·읽기 timeout은 멈춘 스레드를 풀기 위한 보조)
		return new TaskMatchClientFactory(new RestTaskMatchAiEndpoint(ai, properties.internalToken(), properties.timeout()),
			new GmsTaskMatchTransport(gms, llm.path(), llm.apiKey(), llm.timeout()), llm.model());
	}
}
