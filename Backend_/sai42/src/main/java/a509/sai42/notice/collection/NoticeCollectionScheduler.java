package a509.sai42.notice.collection;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 공고 정기 수집 스케줄. 매일 {@code integration.procurement.bid-notice.collection.cron}
 * (기본 {@code 0 0 3 * * *}, {@code zone} 기본 Asia/Seoul)에 {@link NoticeCollectionService#collectDaily()}를 한 번 부른다.
 *
 * <ul>
 *   <li>{@code integration.procurement.bid-notice.collection.enabled=true}일 때만 빈이 만들어진다(기본 false).
 *       {@code sai42.scheduling.enabled=false}(테스트)면 {@code @EnableScheduling}이 꺼져 cron도 돌지 않는다.</li>
 *   <li>애플리케이션 시작 시 외부 호출을 하지 않는다(cron 시각에만 실행, initialDelay 없음).</li>
 *   <li>공통 {@code SyncJobWorker}의 5초 polling은 COMPANY 작업 전용이다. NOTICE 작업의 등록·실행은 이 스케줄이 담당하며
 *       하루 한 번 작업을 만들고 그 자리에서 실행한다. 두 실행자가 같은 작업을 선점하는 경로는 없다
 *       ({@code SyncJobService.claim}은 {@code job_type = 'COMPANY'}, {@code NoticeSyncJobService.claim}은 {@code 'NOTICE'}).</li>
 *   <li>서버가 여러 대여도 같은 조회 범위는 같은 멱등 키라 047 작업은 하나이고, 선점(FOR UPDATE SKIP LOCKED)은 한 서버만 한다.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "integration.procurement.bid-notice.collection", name = "enabled", havingValue = "true")
public class NoticeCollectionScheduler {

	private static final Logger log = LoggerFactory.getLogger(NoticeCollectionScheduler.class);

	private final NoticeCollectionService service;

	public NoticeCollectionScheduler(NoticeCollectionService service) {
		this.service = service;
	}

	@Scheduled(cron = "${integration.procurement.bid-notice.collection.cron}",
		zone = "${integration.procurement.bid-notice.collection.zone}")
	public void collectDaily() {
		NoticeCollectionService.RunReport report = service.collectDaily();
		log.info("공고 정기 수집 종료: {}", report.summary());
	}
}
