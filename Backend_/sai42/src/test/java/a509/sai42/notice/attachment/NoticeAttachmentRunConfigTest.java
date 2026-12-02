package a509.sai42.notice.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.integration.procurement.attachment.NoticeAttachmentDownloader;
import a509.sai42.integration.storage.FileStorage;

/**
 * 첨부 실행 연결: 기본 꺼짐, 켜면 운영값이 모두 있어야 기동, 값이 있으면 처리 단위·스케줄이 만들어진다.
 */
class NoticeAttachmentRunConfigTest {

	@TempDir
	Path temp;

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withUserConfiguration(NoticeAttachmentRunConfig.class)
		.withBean(NoticeAttachmentDownloader.class, () -> mock(NoticeAttachmentDownloader.class))
		.withBean(FileStorage.class, () -> mock(FileStorage.class))
		.withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
		.withBean(TransactionTemplate.class, () -> new TransactionTemplate(mock(PlatformTransactionManager.class)))
		.withBean(Clock.class, Clock::systemUTC);

	@Test
	void 기본_설정에서는_실행_빈이_없다() {
		runner.run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).doesNotHaveBean(NoticeAttachmentPendingDownloads.class);
			assertThat(context).doesNotHaveBean(NoticeAttachmentScheduler.class);
		});
	}

	@Test
	void 켜고_운영값이_모두_있으면_처리_단위와_스케줄을_만든다() {
		runner.withPropertyValues(allValues()).run(context -> {
			assertThat(context).hasNotFailed();
			assertThat(context).hasSingleBean(NoticeAttachmentStorer.class);
			assertThat(context).hasSingleBean(NoticeAttachmentPendingDownloads.class);
			assertThat(context).hasSingleBean(NoticeAttachmentCleanup.class);
			assertThat(context).hasSingleBean(NoticeAttachmentScheduler.class);
			NoticeAttachmentRunProperties properties = context.getBean(NoticeAttachmentRunProperties.class);
			assertThat(properties.storageSettings().retentionClass()).isEqualTo("NOTICE_ATTACHMENT_TEST");
			assertThat(properties.retrySettings().maxAttempts()).isEqualTo(3);
		});
	}

	@Test
	void 켰는데_운영값이_하나라도_비면_기동하지_않는다() {
		for (String missing : List.of("retention-class", "abandon-after", "max-attempts", "retry-interval",
			"temp-directory", "download-interval", "cleanup-interval")) {
			runner.withPropertyValues(allValuesWithout(missing)).run(context ->
				assertThat(context).as(missing + " 없음").hasFailed());
		}
	}

	@Test
	void 스케줄은_설정한_묶음_크기로_다운로드하고_정리는_두_작업을_모두_부른다() {
		NoticeAttachmentPendingDownloads downloads = mock(NoticeAttachmentPendingDownloads.class);
		NoticeAttachmentCleanup cleanup = mock(NoticeAttachmentCleanup.class);
		when(downloads.run(7)).thenReturn(new NoticeAttachmentPendingDownloads.RunResult(List.of(), true, List.of()));
		when(cleanup.cleanAbandoned()).thenReturn(new NoticeAttachmentCleanup.Report(0, 0, 0));
		when(cleanup.retryDeletions()).thenReturn(new NoticeAttachmentCleanup.Report(1, 1, 0));
		NoticeAttachmentScheduler scheduler = new NoticeAttachmentScheduler(downloads, cleanup, 7);

		scheduler.downloadPending();
		scheduler.cleanup();

		verify(downloads).run(7);
		verify(cleanup).cleanAbandoned();
		verify(cleanup).retryDeletions();
	}

	private String[] allValues() {
		return allValuesWithout("");
	}

	private String[] allValuesWithout(String missing) {
		return List.of(
				"sai42.notice.attachment.enabled=true",
				"sai42.notice.attachment.retention-class=NOTICE_ATTACHMENT_TEST",
				"sai42.notice.attachment.abandon-after=2h",
				"sai42.notice.attachment.deletion-retry-after=30m",
				"sai42.notice.attachment.batch-size=10",
				"sai42.notice.attachment.max-attempts=3",
				"sai42.notice.attachment.retry-interval=30m",
				"sai42.notice.attachment.temp-directory=" + temp.toString().replace('\\', '/'),
				"sai42.notice.attachment.download-interval=5m",
				"sai42.notice.attachment.cleanup-interval=10m")
			.stream().filter(v -> missing.isEmpty() || !v.startsWith("sai42.notice.attachment." + missing + "="))
			.toArray(String[]::new);
	}
}
