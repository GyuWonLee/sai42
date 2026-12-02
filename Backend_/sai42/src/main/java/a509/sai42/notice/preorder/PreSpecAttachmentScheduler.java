package a509.sai42.notice.preorder;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 사전규격 첨부 다운로드 주기 실행(NTC-009 후속). {@code sai42.notice.pre-order.attachment.enabled=true}일 때만 빈이 생긴다(기본 꺼짐).
 * 저장기는 공고 첨부 스위치({@code sai42.notice.attachment.enabled})가 켜져야 있으므로 둘 다 켜야 실제로 받는다.
 */
@Component
@ConditionalOnProperty(prefix = "sai42.notice.pre-order.attachment", name = "enabled", havingValue = "true")
public class PreSpecAttachmentScheduler {

	private final PreSpecAttachmentDownloads downloads;
	private final int batchSize;

	public PreSpecAttachmentScheduler(PreSpecAttachmentDownloads downloads,
		@Value("${sai42.notice.pre-order.attachment.batch-size:20}") int batchSize) {
		this.downloads = downloads;
		this.batchSize = Math.max(1, batchSize);
	}

	@Scheduled(fixedDelayString = "${sai42.notice.pre-order.attachment.interval:10m}",
		initialDelayString = "${sai42.notice.pre-order.attachment.interval:10m}")
	public void run() {
		downloads.run(batchSize);
	}
}
