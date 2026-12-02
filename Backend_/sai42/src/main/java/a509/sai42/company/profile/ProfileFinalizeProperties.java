package a509.sai42.company.profile;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 수집 후 프로필 자동 확정 설정.
 *
 * @param batchSize   한 번에 확정할 기업 수
 * @param quietPeriod 기업의 마지막 수집 작업이 끝난 뒤 기다리는 시간. 짧은 간격으로 끝난 작업을 한 번의 확정으로 묶는다
 */
@ConfigurationProperties(prefix = "sai42.profile-finalize")
public record ProfileFinalizeProperties(int batchSize, Duration quietPeriod) {

	public ProfileFinalizeProperties {
		batchSize = batchSize <= 0 ? 20 : batchSize;
		quietPeriod = quietPeriod == null ? Duration.ofSeconds(10) : quietPeriod;
	}
}
