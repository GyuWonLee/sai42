package a509.sai42.integration.procurement.attachment;

import java.net.http.HttpClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.S3StorageProperties;

/**
 * 첨부 다운로드는 파일 스트림을 그대로 저장소에 넘겨야 하므로 RestClient 대신 JDK HttpClient를 쓴다.
 * 리다이렉트는 호스트 재검사를 위해 직접 따라간다(자동 리다이렉트 끔).
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AttachmentDownloadProperties.class)
public class NoticeAttachmentDownloaderConfig {

	private static final Logger log = LoggerFactory.getLogger(NoticeAttachmentDownloaderConfig.class);

	@Bean
	NoticeAttachmentDownloader noticeAttachmentDownloader(AttachmentDownloadProperties properties,
		FileStorage fileStorage, ObjectProvider<S3StorageProperties> s3Properties) {
		AttachmentDownloadProperties effective = effectiveProperties(properties, s3Properties.getIfAvailable());
		HttpClient httpClient = HttpClient.newBuilder()
			.connectTimeout(effective.connectTimeout())
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();
		return new NoticeAttachmentDownloader(httpClient, fileStorage, effective);
	}

	/**
	 * S3 저장소는 자체 업로드 상한을 넘으면 크기 초과가 아닌 저장소 오류를 던진다. 첨부 상한을 그 값 이하로 맞춰
	 * 큰 첨부가 TOO_LARGE(재시도 안 함)로 분류되게 한다. 로컬 저장소는 상한이 없어 설정값을 그대로 쓴다.
	 */
	static AttachmentDownloadProperties effectiveProperties(AttachmentDownloadProperties properties,
		S3StorageProperties s3) {
		if (s3 == null) {
			return properties;
		}
		AttachmentDownloadProperties effective = properties.withStorageLimit(s3.maxUploadBytes());
		if (effective.maxBytes() < properties.maxBytes()) {
			log.info("첨부 다운로드 상한을 저장소 업로드 상한에 맞춰 줄였습니다. configured={} effective={}",
				properties.maxBytes(), effective.maxBytes());
		}
		return effective;
	}
}
