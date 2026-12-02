package a509.sai42.notice.attachment;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 공고 첨부 주기 실행. {@link NoticeAttachmentRunConfig}가 켜졌을 때만 만들어진다.
 *
 * <ul>
 *   <li>다운로드: {@code download-interval}마다 PENDING을 최대 {@code batch-size}건 점유해 저장한다. 저장소 쪽 실패가 나면 그 실행은
 *       남은 점유를 되돌리고 멈추며(WARN), 다음 실행에서 다시 고른다.</li>
 *   <li>정리: {@code cleanup-interval}마다 버려진 예약(UPLOAD_PENDING) 정리와 삭제 재처리를 한다.</li>
 *   <li>모두 fixed delay라 같은 작업이 겹치지 않는다. 트랜잭션 밖에서 부른다(처리 단위가 트랜잭션 안 호출을 거절한다).
 *       한 실행이 예외로 끝나도 Spring 스케줄러가 오류를 기록하고 다음 실행을 이어간다.</li>
 * </ul>
 */
public class NoticeAttachmentScheduler {

	private static final Logger log = LoggerFactory.getLogger(NoticeAttachmentScheduler.class);

	private final NoticeAttachmentPendingDownloads downloads;
	private final NoticeAttachmentCleanup cleanup;
	private final int batchSize;

	public NoticeAttachmentScheduler(NoticeAttachmentPendingDownloads downloads, NoticeAttachmentCleanup cleanup,
		int batchSize) {
		this.downloads = Objects.requireNonNull(downloads, "downloads");
		this.cleanup = Objects.requireNonNull(cleanup, "cleanup");
		if (batchSize <= 0) {
			throw new IllegalArgumentException("batchSize must be positive");
		}
		this.batchSize = batchSize;
	}

	@Scheduled(fixedDelayString = "${sai42.notice.attachment.download-interval}",
		initialDelayString = "${sai42.notice.attachment.download-interval}")
	public void downloadPending() {
		NoticeAttachmentPendingDownloads.RunResult result = downloads.run(batchSize);
		if (result.storageUnavailable()) {
			log.warn("공고 첨부 저장소 실패로 이번 실행을 멈춤: processed={} released={}", result.processed().size(),
				result.released().size());
		} else if (!result.processed().isEmpty()) {
			log.info("공고 첨부 다운로드 실행: processed={}", result.processed().size());
		}
	}

	@Scheduled(fixedDelayString = "${sai42.notice.attachment.cleanup-interval}",
		initialDelayString = "${sai42.notice.attachment.cleanup-interval}")
	public void cleanup() {
		NoticeAttachmentCleanup.Report abandoned = cleanup.cleanAbandoned();
		NoticeAttachmentCleanup.Report retried = cleanup.retryDeletions();
		if (abandoned.claimed() > 0 || retried.claimed() > 0) {
			log.info("공고 첨부 정리: abandoned={} retried={}", abandoned, retried);
		}
	}
}
