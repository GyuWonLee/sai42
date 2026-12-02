package a509.sai42.integration.storage;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

class S3StorageConfigTest {
	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withUserConfiguration(PropertiesConfig.class, S3StorageConfig.class);

	@Test
	void s3ModeCreatesStorageWithoutLocalSigningSecret() {
		runner.withPropertyValues("sai42.file-storage.type=s3", "sai42.file-storage.s3.bucket=test-bucket",
			"sai42.file-storage.s3.region=ap-northeast-2").run(context -> {
			assertThat(context).hasNotFailed().hasSingleBean(S3FileStorage.class);
			assertThat(context).doesNotHaveBean(LocalFileStorage.class);
		});
	}

	@Test
	void s3ModeWithoutBucketFailsAtStartup() {
		runner.withPropertyValues("sai42.file-storage.type=s3", "sai42.file-storage.s3.region=ap-northeast-2")
			.run(context -> assertThat(context).hasFailed());
	}

	@Test
	void localModeDoesNotRequireS3Properties() {
		runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(S3StorageProperties.class));
	}

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties(FileStorageProperties.class)
	static class PropertiesConfig { }
}
