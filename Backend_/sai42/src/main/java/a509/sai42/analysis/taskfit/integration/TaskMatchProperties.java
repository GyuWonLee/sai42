package a509.sai42.analysis.taskfit.integration;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 9.6 과업 적합도 AI 내부 호출(준비·후처리) 설정(11-11). 운영 주소·내부 토큰은 인프라가 배치한다(11-09 협의 8번).
 * 토큰은 운영 비밀로만 주입하고 로그에 남기지 않는다. 켜는 시점은 BE3가 개방 순서에 맞춰 정한다.
 *
 * @param baseUrl       AI 내부 주소(경로 {@code /internal/v1/task-matches[/prepare]} 앞부분)
 * @param internalToken {@code Authorization: Bearer} 값
 * @param timeout       준비·후처리 HTTP 한 번의 시간 제한(재시도 없음)
 */
@ConfigurationProperties("sai42.analysis.task-match")
public record TaskMatchProperties(boolean enabled, String baseUrl, String internalToken, Duration timeout) {

	public TaskMatchProperties {
		timeout = timeout == null ? Duration.ofSeconds(30) : timeout;
	}

	/** 켤 때 필요한 값이 모두 있는지. */
	public void requireConfigured() {
		if (baseUrl == null || baseUrl.isBlank() || internalToken == null || internalToken.isBlank()) {
			throw new IllegalStateException("9.6 task match requires BE3_TASK_MATCH_BASE_URL and BE3_TASK_MATCH_INTERNAL_TOKEN");
		}
	}
}
