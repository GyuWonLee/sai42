package a509.sai42.company.profile;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 수집이 끝난 기업의 프로필을 자동으로 확정한다. 아래를 모두 만족하는 기업이 대상이다.
 * <ol>
 *   <li>마지막 확정(053 basis_at) 이후에 끝난(SUCCEEDED·FAILED) 수집 작업이 있다</li>
 *   <li>빠른 출처(국세청·금융위·나라장터 업체·제재·국민연금)에 진행 중(QUEUED·PROCESSING, 재시도 대기 포함) 작업이 없다</li>
 *   <li>마지막 작업이 끝나고 quietPeriod가 지났다</li>
 * </ol>
 * 첫 확정은 빠른 출처가 모두 끝나면 하고, 느린 출처(낙찰·NTIS·특허)는 끝날 때마다 다음 버전을 만든다.
 * 기업 행을 잠근 뒤 조건을 다시 확인하므로 서버가 여러 대여도 한 번만 확정한다. 기업마다 트랜잭션을 나눠 한 기업의 실패가
 * 다른 기업을 막지 않는다. 스케줄은 sai42.scheduling.enabled=false(테스트)면 꺼지며, 테스트는 {@link #runOnce()}를 직접 호출한다.
 */
@Component
@EnableConfigurationProperties(ProfileFinalizeProperties.class)
public class ProfileFinalizeWorker {

	static final String CHANGE_REASON = "PROFILE_SYNC";
	private static final Logger log = LoggerFactory.getLogger(ProfileFinalizeWorker.class);

	// 확정 대상 조건. :companyId가 null이면 모든 기업
	private static final String DUE = """
		SELECT c.company_id
		FROM external_api_sync_jobs j
		JOIN company_source_connections c ON c.id = j.company_source_connection_id
		WHERE j.job_status IN ('SUCCEEDED', 'FAILED') AND j.completed_at IS NOT NULL
		  AND (CAST(:companyId AS uuid) IS NULL OR c.company_id = CAST(:companyId AS uuid))
		GROUP BY c.company_id
		HAVING max(j.completed_at) > COALESCE((
		           SELECT max(r.basis_at) FROM company_profile_revisions r
		           WHERE r.company_id = c.company_id AND r.profile_status = 'FINALIZED'), '-infinity'::timestamptz)
		   AND max(j.completed_at) <= :quietBefore
		   AND NOT EXISTS (
		       SELECT 1 FROM external_api_sync_jobs active
		       JOIN company_source_connections ac ON ac.id = active.company_source_connection_id
		       WHERE ac.company_id = c.company_id AND active.job_status IN ('QUEUED', 'PROCESSING')
		         AND (active.source_system, active.domain_code) IN (
		             ('NTS', 'BUSINESS_STATUS'), ('FSC', 'CORP_OUTLINE'), ('G2B', 'VENDOR'), ('G2B', 'SANCTION'),
		             ('NPS', 'WORKPLACE')))
		ORDER BY max(j.completed_at), c.company_id
		LIMIT :limit
		""";

	private final NamedParameterJdbcTemplate jdbc;
	private final TransactionTemplate transactionTemplate;
	private final ProfileFinalizer finalizer;
	private final ProfileFinalizeProperties properties;
	private final Clock clock;

	public ProfileFinalizeWorker(NamedParameterJdbcTemplate jdbc, TransactionTemplate transactionTemplate,
		ProfileFinalizer finalizer, ProfileFinalizeProperties properties, Clock clock) {
		this.jdbc = jdbc;
		this.transactionTemplate = transactionTemplate;
		this.finalizer = finalizer;
		this.properties = properties;
		this.clock = clock;
	}

	@Scheduled(fixedDelayString = "${sai42.profile-finalize.poll-interval-ms:10000}")
	public void poll() {
		runOnce();
	}

	/**
	 * 확정 대상 기업을 한 묶음 확정한다.
	 *
	 * @return 확정한 기업 수
	 */
	public int runOnce() {
		int finalized = 0;
		for (UUID companyId : due(null, properties.batchSize())) {
			try {
				if (finalizeIfDue(companyId)) {
					finalized++;
				}
			} catch (RuntimeException e) {
				log.warn("프로필 자동 확정 실패 companyId={} cause={}", companyId, e.toString());
			}
		}
		return finalized;
	}

	/**
	 * 기업 하나를 자체 트랜잭션에서 확정한다. 기업 행을 잠근 뒤 조건을 다시 보며, 조건이 안 맞으면(다른 서버가 먼저 확정 등) 건너뛴다.
	 *
	 * @return 확정했으면 true
	 */
	boolean finalizeIfDue(UUID companyId) {
		return Boolean.TRUE.equals(transactionTemplate.execute(status -> lockAndFinalize(companyId)));
	}

	private boolean lockAndFinalize(UUID companyId) {
		jdbc.queryForList("SELECT id FROM companies WHERE id = :id FOR UPDATE",
			new MapSqlParameterSource("id", companyId), UUID.class);
		if (due(companyId, 1).isEmpty()) {
			return false;
		}
		finalizer.finalizeProfile(companyId, CHANGE_REASON);
		return true;
	}

	private List<UUID> due(UUID companyId, int limit) {
		Instant quietBefore = clock.instant().truncatedTo(ChronoUnit.MICROS).minus(properties.quietPeriod());
		return jdbc.queryForList(DUE, new MapSqlParameterSource().addValue("companyId", companyId)
			.addValue("quietBefore", Timestamp.from(quietBefore)).addValue("limit", limit), UUID.class);
	}
}
