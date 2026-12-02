package a509.sai42.notice.attachment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.integration.procurement.attachment.NoticeAttachmentDownloader;
import a509.sai42.integration.storage.FileStorage;

/**
 * 공고 첨부 다운로드 → 007 저장 → 006 연결과 버려진 예약 정리의 실행 연결.
 *
 * <p>{@code sai42.notice.attachment.enabled=true}일 때만 빈을 만든다(기본 false). 켜면 설정값이 모두 있어야 하며
 * 하나라도 비면 기동이 실패한다({@link NoticeAttachmentRunProperties}). 처리 규칙(점유·재시도·저장소 실패 중단·003 DRAFT만)은
 * {@link NoticeAttachmentPendingDownloads}·{@link NoticeAttachmentStorer}·{@link NoticeAttachmentCleanup}가 가진다.</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "sai42.notice.attachment", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(NoticeAttachmentRunProperties.class)
class NoticeAttachmentRunConfig {

	@Bean
	StoredObjectStore noticeStoredObjectStore(JdbcTemplate jdbcTemplate) {
		return new StoredObjectStore(jdbcTemplate);
	}

	@Bean
	NoticeAttachmentStorer noticeAttachmentStorer(NoticeAttachmentDownloader downloader, FileStorage storage,
		StoredObjectStore noticeStoredObjectStore, JdbcTemplate jdbcTemplate, TransactionTemplate transactionTemplate,
		NoticeAttachmentRunProperties properties) {
		Path temp = properties.tempPath();
		try {
			Files.createDirectories(temp);
		} catch (IOException e) {
			throw new UncheckedIOException("첨부 임시 디렉터리를 만들 수 없습니다: " + temp, e);
		}
		return new NoticeAttachmentStorer(downloader, storage, noticeStoredObjectStore, jdbcTemplate, transactionTemplate,
			properties.storageSettings(), temp);
	}

	@Bean
	NoticeAttachmentPendingDownloads noticeAttachmentPendingDownloads(JdbcTemplate jdbcTemplate,
		NoticeAttachmentStorer noticeAttachmentStorer, TransactionTemplate transactionTemplate, Clock clock,
		NoticeAttachmentRunProperties properties) {
		return new NoticeAttachmentPendingDownloads(jdbcTemplate, noticeAttachmentStorer, properties.retrySettings(),
			transactionTemplate, clock);
	}

	@Bean
	NoticeAttachmentCleanup noticeAttachmentCleanup(FileStorage storage, StoredObjectStore noticeStoredObjectStore,
		TransactionTemplate transactionTemplate, NoticeAttachmentRunProperties properties) {
		return new NoticeAttachmentCleanup(storage, noticeStoredObjectStore, transactionTemplate,
			properties.storageSettings());
	}

	@Bean
	NoticeAttachmentScheduler noticeAttachmentScheduler(NoticeAttachmentPendingDownloads noticeAttachmentPendingDownloads,
		NoticeAttachmentCleanup noticeAttachmentCleanup, NoticeAttachmentRunProperties properties) {
		properties.requireIntervals();
		return new NoticeAttachmentScheduler(noticeAttachmentPendingDownloads, noticeAttachmentCleanup,
			properties.batchSize());
	}
}
