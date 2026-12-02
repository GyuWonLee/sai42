package a509.sai42.integration.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sai42.file-storage.s3")
public record S3StorageProperties(String bucket, String region, Long maxUploadBytes) {

	public S3StorageProperties {
		if (bucket == null || bucket.isBlank() || region == null || region.isBlank()) {
			throw new IllegalArgumentException("S3 bucket과 region이 필요합니다.");
		}
		maxUploadBytes = maxUploadBytes == null ? 20L * 1024 * 1024 : maxUploadBytes;
		if (maxUploadBytes <= 0) {
			throw new IllegalArgumentException("S3 최대 업로드 크기는 양수여야 합니다.");
		}
	}
}
