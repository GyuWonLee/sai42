package a509.sai42.integration.storage;

import java.time.Duration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "sai42.file-storage", name = "type", havingValue = "s3")
@EnableConfigurationProperties(S3StorageProperties.class)
class S3StorageConfig {

	@Bean(destroyMethod = "close")
	S3Client s3Client(S3StorageProperties properties) {
		return S3Client.builder().region(Region.of(properties.region()))
			.httpClientBuilder(UrlConnectionHttpClient.builder()
				.connectionTimeout(Duration.ofSeconds(5)).socketTimeout(Duration.ofSeconds(30)))
			.overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(60)))
			.build();
	}

	@Bean(destroyMethod = "close")
	S3Presigner s3Presigner(S3StorageProperties properties) {
		return S3Presigner.builder().region(Region.of(properties.region())).build();
	}

	@Bean
	S3FileStorage s3FileStorage(S3Client client, S3Presigner presigner,
		S3StorageProperties s3, FileStorageProperties properties) {
		return new S3FileStorage(client, presigner, s3, properties.signedUrlMaxTtl());
	}
}
