package a509.sai42.notice.classification;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 분류(NTC-002 v1) 도입 전에 확정된 공고 버전(FINALIZED, 신청 단위 버전 포함) 중 124 행이 없는 것을 분류한다.
 *
 * <ul>
 *   <li>139를 내지 않는다(재분류 이벤트는 별도 협의). 건마다 각자 트랜잭션, 한 건이 실패해도 다음 건으로 넘어간다.</li>
 *   <li>목록 원문(041)이 보관 기한으로 지워진 버전은 공고명만으로 분류된다(basis에 SOURCE_LIST_ITEM_UNAVAILABLE).</li>
 *   <li>대상이 없어지면 스위치를 끈다. 새 버전은 최종화 TX에서 바로 분류된다.</li>
 * </ul>
 */
@Service
public class NoticeClassificationBackfillRunner {

	private static final Logger log = LoggerFactory.getLogger(NoticeClassificationBackfillRunner.class);

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeClassificationWriter writer;
	private final TransactionTemplate transaction;

	public NoticeClassificationBackfillRunner(NamedParameterJdbcTemplate jdbc, NoticeClassificationWriter writer,
		PlatformTransactionManager transactionManager) {
		this.jdbc = jdbc;
		this.writer = writer;
		this.transaction = new TransactionTemplate(transactionManager);
	}

	public Summary runOnce(int limit) {
		List<UUID> candidates = jdbc.queryForList("""
			SELECT v.id FROM opportunity_revision v
			WHERE v.revision_status = 'FINALIZED'
			  AND NOT EXISTS (SELECT 1 FROM opportunity_classifications c WHERE c.opportunity_revision_id = v.id)
			ORDER BY v.finalized_at DESC, v.id
			LIMIT :limit
			""", new MapSqlParameterSource("limit", limit), UUID.class);
		int classified = 0;
		int failed = 0;
		for (UUID revisionId : candidates) {
			try {
				Boolean done = transaction.execute(status -> writer.classify(revisionId));
				if (Boolean.TRUE.equals(done)) {
					classified++;
				}
			} catch (RuntimeException e) {
				failed++;
				log.warn("공고 분류 백필 실패 revisionId={}: {}", revisionId, e.toString());
			}
		}
		Summary summary = new Summary(candidates.size(), classified, failed);
		log.info("공고 분류 백필 실행: 대상 {}, 분류 {}, 실패 {}", summary.candidates(), summary.classified(), summary.failed());
		return summary;
	}

	public record Summary(int candidates, int classified, int failed) {
	}

	/** 주기 실행. {@code sai42.notice.classification-backfill.enabled=true}일 때만 빈이 만들어진다(기본 false). */
	@Component
	@ConditionalOnProperty(prefix = "sai42.notice.classification-backfill", name = "enabled", havingValue = "true")
	@EnableConfigurationProperties(Scheduler.Properties.class)
	public static class Scheduler {

		private final NoticeClassificationBackfillRunner runner;
		private final Properties properties;

		public Scheduler(NoticeClassificationBackfillRunner runner, Properties properties) {
			this.runner = runner;
			this.properties = properties;
		}

		@Scheduled(fixedDelayString = "${sai42.notice.classification-backfill.interval:10m}",
			initialDelayString = "${sai42.notice.classification-backfill.initial-delay:1m}")
		public void run() {
			runner.runOnce(properties.batchSize());
		}

		@ConfigurationProperties(prefix = "sai42.notice.classification-backfill")
		public record Properties(boolean enabled, Duration interval, int batchSize) {

			public Properties {
				interval = interval == null ? Duration.ofMinutes(10) : interval;
				batchSize = batchSize <= 0 ? 200 : batchSize;
			}
		}
	}
}
