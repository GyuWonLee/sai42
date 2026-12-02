package a509.sai42.integration.storage;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 저장소 구현 선택. local은 로컬 폴더, s3는 별도 설정의 AWS 저장소를 사용한다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(FileStorageProperties.class)
public class FileStorageConfig {

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnProperty(prefix = "sai42.file-storage", name = "type", havingValue = "local", matchIfMissing = true)
	static class LocalStorageConfig {

		@Bean
		LocalUrlSigner localUrlSigner(FileStorageProperties properties, Clock clock) {
			return new LocalUrlSigner(properties.signingSecret(), clock);
		}

		@Bean
		LocalFileStorage fileStorage(FileStorageProperties properties, LocalUrlSigner signer, Clock clock) {
			return new LocalFileStorage(properties, signer, clock);
		}
	}
}
