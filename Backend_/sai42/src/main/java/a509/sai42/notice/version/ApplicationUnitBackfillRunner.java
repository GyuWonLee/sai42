package a509.sai42.notice.version;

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
 * 신청 단위 A안 이전에 확정된 공고 버전에 신청 단위를 한 번 채운다(BE3 11-05 4번 — 어댑터 매핑 + 단위 백필).
 *
 * <ul>
 *   <li><b>대상</b>: 공고(ANNOUNCEMENT)별 최신 FINALIZED 버전 중 단위 버전이 아직 없는 것.</li>
 *   <li><b>단위 키를 확정할 수 있을 때만</b>: 봉인된 기초금액 조회가 EMPTY(정상 0건 → DEFAULT)이거나 기초금액(017) 행이 있을 때.
 *       COLLECTED인데 017 행이 없으면(기초금액 저장 전 버전) 분류를 알 수 없어 건너뛴다(추측해 DEFAULT로 만들지 않음).</li>
 *   <li><b>139를 새로 내지 않는다</b>: 이전에 부모 버전 기준으로 등록된 139 행은 어댑터({@code ChangedNoticeResolver.targetUnits})가 단위로
 *       매핑한다.</li>
 *   <li>건마다 각자 트랜잭션(002 FOR UPDATE → 003 FOR SHARE). 한 건이 실패해도 다음 건으로 넘어간다. 대상이 없어지면 스위치를 끈다.</li>
 * </ul>
 */
@Service
public class ApplicationUnitBackfillRunner {

	private static final Logger log = LoggerFactory.getLogger(ApplicationUnitBackfillRunner.class);

	private final NamedParameterJdbcTemplate jdbc;
	private final ApplicationUnitWriter writer;
	private final TransactionTemplate transaction;

	public ApplicationUnitBackfillRunner(NamedParameterJdbcTemplate jdbc, ApplicationUnitWriter writer,
		PlatformTransactionManager transactionManager) {
		this.jdbc = jdbc;
		this.writer = writer;
		this.transaction = new TransactionTemplate(transactionManager);
	}

	public Summary runOnce(int limit) {
		List<Candidate> candidates = candidates(limit);
		int filled = 0;
		int skipped = 0;
		int failed = 0;
		for (Candidate candidate : candidates) {
			if (!candidate.unitKeyKnown()) {
				skipped++;
				log.warn("신청 단위 백필 건너뜀(기초금액 미저장) revisionId={}", candidate.revisionId());
				continue;
			}
			try {
				transaction.executeWithoutResult(status -> {
					jdbc.queryForList("SELECT id FROM opportunity WHERE id = :opp FOR UPDATE",
						new MapSqlParameterSource("opp", candidate.opportunityId()), UUID.class);
					jdbc.queryForList("SELECT id FROM opportunity_revision WHERE id = :rev FOR SHARE",
						new MapSqlParameterSource("rev", candidate.revisionId()), UUID.class);
					writer.ensureUnits(candidate.revisionId(), false);
				});
				filled++;
			} catch (RuntimeException e) {
				failed++;
				log.warn("신청 단위 백필 실패 revisionId={}: {}", candidate.revisionId(), e.toString());
			}
		}
		Summary summary = new Summary(candidates.size(), filled, skipped, failed);
		log.info("신청 단위 백필 실행: 대상 {}, 채움 {}, 기초금액 미저장 건너뜀 {}, 실패 {}", summary.candidates(), summary.filled(),
			summary.skipped(), summary.failed());
		return summary;
	}

	/** 공고별 최신 FINALIZED 버전 중 단위 버전이 없는 것. */
	List<Candidate> candidates(int limit) {
		return jdbc.query("""
			SELECT v.id, v.opportunity_id,
			       (v.input_components_json -> 'components' -> 'basis_amount' ->> 'status' = 'EMPTY'
			        OR EXISTS (SELECT 1 FROM notice_base_amount b WHERE b.opportunity_revision_id = v.id)) AS key_known
			FROM opportunity_revision v JOIN opportunity o ON o.id = v.opportunity_id
			WHERE o.unit_type = 'ANNOUNCEMENT' AND v.revision_status = 'FINALIZED'
			  AND NOT EXISTS (SELECT 1 FROM opportunity_revision n WHERE n.opportunity_id = v.opportunity_id
			                  AND n.revision_status = 'FINALIZED' AND n.revision_no > v.revision_no)
			  AND NOT EXISTS (SELECT 1 FROM opportunity_revision c WHERE c.parent_opportunity_revision_id = v.id)
			ORDER BY v.finalized_at DESC, v.id
			LIMIT :limit
			""", new MapSqlParameterSource("limit", limit), (rs, n) -> new Candidate(rs.getObject("id", UUID.class),
			rs.getObject("opportunity_id", UUID.class), rs.getBoolean("key_known")));
	}

	record Candidate(UUID revisionId, UUID opportunityId, boolean unitKeyKnown) {
	}

	public record Summary(int candidates, int filled, int skipped, int failed) {
	}

	/**
	 * 주기 실행. {@code sai42.notice.application-unit-backfill.enabled=true}일 때만 빈이 만들어진다(기본 false).
	 */
	@Component
	@ConditionalOnProperty(prefix = "sai42.notice.application-unit-backfill", name = "enabled", havingValue = "true")
	@EnableConfigurationProperties(Scheduler.Properties.class)
	public static class Scheduler {

		private final ApplicationUnitBackfillRunner runner;
		private final Properties properties;

		public Scheduler(ApplicationUnitBackfillRunner runner, Properties properties) {
			this.runner = runner;
			this.properties = properties;
		}

		@Scheduled(fixedDelayString = "${sai42.notice.application-unit-backfill.interval:10m}",
			initialDelayString = "${sai42.notice.application-unit-backfill.interval:10m}")
		public void run() {
			runner.runOnce(properties.batchSize());
		}

		@ConfigurationProperties(prefix = "sai42.notice.application-unit-backfill")
		public record Properties(boolean enabled, Duration interval, int batchSize) {

			public Properties {
				interval = interval == null ? Duration.ofMinutes(10) : interval;
				batchSize = batchSize <= 0 ? 100 : batchSize;
			}
		}
	}
}
