package a509.sai42.integration.procurement.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import a509.sai42.integration.storage.S3StorageProperties;

class NoticeAttachmentDownloaderConfigTest {

	@Test
	void S3_업로드_상한이_더_작으면_첨부_상한을_그_값으로_줄인다() {
		var properties = properties(100L * 1024 * 1024);
		var s3 = new S3StorageProperties("bucket", "ap-northeast-2", 20L * 1024 * 1024);

		var effective = NoticeAttachmentDownloaderConfig.effectiveProperties(properties, s3);

		assertThat(effective.maxBytes()).isEqualTo(20L * 1024 * 1024);
		assertThat(effective.allowedHosts()).isEqualTo(properties.allowedHosts());
		assertThat(effective.downloadTimeout()).isEqualTo(properties.downloadTimeout());
	}

	@Test
	void S3_상한이_더_크거나_로컬_저장소면_설정값을_그대로_쓴다() {
		var properties = properties(1_000L);

		assertThat(NoticeAttachmentDownloaderConfig.effectiveProperties(properties,
			new S3StorageProperties("bucket", "ap-northeast-2", 5_000L)).maxBytes()).isEqualTo(1_000L);
		assertThat(NoticeAttachmentDownloaderConfig.effectiveProperties(properties, null).maxBytes()).isEqualTo(1_000L);
	}

	@Test
	void 기본값과_제한_시간_검증() {
		var defaults = new AttachmentDownloadProperties(null, null, null, null, null, null);

		assertThat(defaults.maxBytes()).isEqualTo(100L * 1024 * 1024);
		assertThat(defaults.downloadTimeout()).isEqualTo(Duration.ofMinutes(2));
		assertThatThrownBy(() -> new AttachmentDownloadProperties(null, null, null, null, null, Duration.ZERO))
			.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("download-timeout");
		assertThatThrownBy(() -> new AttachmentDownloadProperties(null, null, null, Duration.ofSeconds(-1), null, null))
			.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("read-timeout");
	}

	private static AttachmentDownloadProperties properties(long maxBytes) {
		return new AttachmentDownloadProperties(List.of("g2b.go.kr"), maxBytes, Duration.ofSeconds(5),
			Duration.ofSeconds(30), 3, Duration.ofMinutes(2));
	}
}
