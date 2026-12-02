package a509.sai42.collection;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * 기업 외부 API 수집 작업(ERD 047)과 기업·출처 연결(046). service-rules 151~163.
 * <ul>
 *   <li>등록: 같은 멱등 키면 기존 작업. 같은 키에 출처·범위·완료 기준이 다르면 409 IDEMPOTENCY_KEY_REUSED</li>
 *   <li>가져가기: FOR UPDATE SKIP LOCKED로 잡고 시도 수 +1, 새 점유 토큰·만료 시각을 준다</li>
 *   <li>진행 위치·완료·실패: 점유 토큰과 PROCESSING 상태가 맞을 때만 반영한다(늦게 끝난 이전 작업자가 덮어쓰지 못함)</li>
 *   <li>실패: 재시도 가능하고 시도 수가 남으면 대기 후 QUEUED, 아니면 FAILED</li>
 * </ul>
 * 외부 호출은 이 서비스 밖(작업자·수집기)에서 트랜잭션 없이 한다.
 */
@Service
public class SyncJobService {

	static final String JOB_TYPE_COMPANY = "COMPANY";
	static final String LEASE_EXPIRED = "LEASE_EXPIRED";
	private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
	};
	private static final String SUMMARY_SELECT = """
		SELECT j.id, j.source_system, j.domain_code, j.scope_json::text AS scope, j.job_status, j.attempt_count,
		       j.requested_at, j.started_at, j.completed_at, j.error_code, j.checkpoint_json::text AS checkpoint
		FROM external_api_sync_jobs j
		JOIN company_source_connections c ON c.id = j.company_source_connection_id
		""";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final CollectionProperties properties;
	private final Clock clock;

	public SyncJobService(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper, CollectionProperties properties,
		Clock clock) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.properties = properties;
		this.clock = clock;
	}

	/**
	 * 기업 수집 작업 등록. 046 연결이 없으면 ACTIVE로 만든다.
	 */
	@Transactional
	public Enqueued enqueue(EnqueueCommand command) {
		Instant now = now();
		UUID connectionId = ensureConnection(command.companyId(), command.sourceSystem(), command.domainCode());
		String scope = json(command.scope());
		String criteria = envelope(command.completionCriteria());
		List<UUID> created = jdbc.queryForList("""
			INSERT INTO external_api_sync_jobs (id, company_source_connection_id, job_type, source_system, domain_code,
			    scope_json, idempotency_key, job_status, attempt_count, max_attempts, requested_at, collection_complete,
			    checkpoint_json, completion_criteria_json)
			VALUES (:id, :connectionId, 'COMPANY', :source, :domain, CAST(:scope AS jsonb), :key, 'QUEUED', 0,
			        :maxAttempts, :now, false, '{"schema_version":1}'::jsonb, CAST(:criteria AS jsonb))
			ON CONFLICT (idempotency_key) DO NOTHING
			RETURNING id
			""", new MapSqlParameterSource()
			.addValue("id", IdGenerator.newId()).addValue("connectionId", connectionId)
			.addValue("source", command.sourceSystem()).addValue("domain", command.domainCode())
			.addValue("scope", scope).addValue("key", command.idempotencyKey())
			.addValue("maxAttempts", properties.maxAttempts()).addValue("now", ts(now))
			.addValue("criteria", criteria), UUID.class);
		if (!created.isEmpty()) {
			return new Enqueued(created.getFirst(), true);
		}
		// 같은 키의 기존 작업은 등록 내용이 같을 때만 그대로 돌려준다
		List<UUID> same = jdbc.queryForList("""
			SELECT id FROM external_api_sync_jobs
			WHERE idempotency_key = :key AND company_source_connection_id = :connectionId AND source_system = :source
			  AND domain_code = :domain AND scope_json = CAST(:scope AS jsonb)
			  AND completion_criteria_json = CAST(:criteria AS jsonb)
			""", new MapSqlParameterSource().addValue("key", command.idempotencyKey())
			.addValue("connectionId", connectionId).addValue("source", command.sourceSystem())
			.addValue("domain", command.domainCode()).addValue("scope", scope).addValue("criteria", criteria),
			UUID.class);
		if (same.isEmpty()) {
			throw new BusinessException(CommonErrorCode.IDEMPOTENCY_KEY_REUSED);
		}
		return new Enqueued(same.getFirst(), false);
	}

	/**
	 * 실행할 작업을 최대 limit건 가져간다(대기 시각이 지난 QUEUED, 시도 수가 남은 것만). 먼저 등록된 것부터.
	 */
	@Transactional
	public List<SyncJob> claim(String owner, int limit) {
		Instant now = now();
		List<UUID> ids = jdbc.queryForList("""
			WITH picked AS (
			    SELECT id FROM external_api_sync_jobs
			    WHERE job_type = 'COMPANY' AND job_status = 'QUEUED'
			      AND (next_retry_at IS NULL OR next_retry_at <= :now) AND attempt_count < max_attempts
			    ORDER BY requested_at, id
			    FOR UPDATE SKIP LOCKED
			    LIMIT :limit)
			UPDATE external_api_sync_jobs j
			SET job_status = 'PROCESSING', attempt_count = j.attempt_count + 1,
			    started_at = COALESCE(j.started_at, :now), next_retry_at = NULL,
			    lease_owner = :owner, lease_token = gen_random_uuid(), lease_expires_at = :expires,
			    updated_at = :now
			FROM picked
			WHERE j.id = picked.id
			RETURNING j.id
			""", new MapSqlParameterSource().addValue("now", ts(now)).addValue("limit", limit)
			.addValue("owner", owner).addValue("expires", ts(now.plus(properties.lease()))), UUID.class);
		if (ids.isEmpty()) {
			return List.of();
		}
		jdbc.update("""
			UPDATE company_source_connections c SET last_attempt_at = :now, updated_at = :now
			FROM external_api_sync_jobs j
			WHERE j.id IN (:ids) AND c.id = j.company_source_connection_id
			""", new MapSqlParameterSource().addValue("now", ts(now)).addValue("ids", ids));
		return jdbc.query("""
			SELECT j.id, j.company_source_connection_id, c.company_id, j.source_system, j.domain_code,
			       j.scope_json::text AS scope, j.checkpoint_json::text AS checkpoint, j.attempt_count, j.max_attempts,
			       j.lease_token
			FROM external_api_sync_jobs j
			JOIN company_source_connections c ON c.id = j.company_source_connection_id
			WHERE j.id IN (:ids)
			ORDER BY j.requested_at, j.id
			""", new MapSqlParameterSource("ids", ids), this::jobRow);
	}

	/**
	 * 적재 직전 점유 확인. 호출한 트랜잭션 안에서 작업 행을 잠그고(UPDATE) 점유 시간을 연장한다.
	 * PROCESSING이 아니거나 토큰이 다르거나 점유 시간이 지났으면 false이며, 커밋까지 다른 작업자가 점유를 바꾸지 못한다.
	 */
	@Transactional
	public boolean holdLease(UUID jobId, UUID leaseToken) {
		Instant now = now();
		return jdbc.update("""
			UPDATE external_api_sync_jobs
			SET lease_expires_at = :expires, updated_at = :now
			WHERE id = :id AND lease_token = :token AND job_status = 'PROCESSING' AND lease_expires_at > :now
			""", new MapSqlParameterSource().addValue("id", jobId).addValue("token", leaseToken)
			.addValue("now", ts(now)).addValue("expires", ts(now.plus(properties.lease())))) == 1;
	}

	/**
	 * 진행 위치를 옮기고 점유 시간을 연장한다. 점유를 잃었거나 위치가 그사이 바뀌었으면 false.
	 */
	@Transactional
	public boolean saveCheckpoint(UUID jobId, UUID leaseToken, Map<String, Object> expected,
		Map<String, Object> next) {
		Instant now = now();
		return jdbc.update("""
			UPDATE external_api_sync_jobs
			SET checkpoint_json = CAST(:next AS jsonb), lease_expires_at = :expires, updated_at = :now
			WHERE id = :id AND lease_token = :token AND job_status = 'PROCESSING' AND lease_expires_at > :now
			  AND checkpoint_json = CAST(:expected AS jsonb)
			""", new MapSqlParameterSource().addValue("id", jobId).addValue("token", leaseToken)
			.addValue("next", envelope(next)).addValue("expected", envelope(expected)).addValue("now", ts(now))
			.addValue("expires", ts(now.plus(properties.lease())))) == 1;
	}

	/**
	 * 정의된 범위를 다 수집했다. 완료 증거와 함께 SUCCEEDED, 046 최근 성공 시각 기록. 점유를 잃었으면 false.
	 */
	@Transactional
	public boolean complete(UUID jobId, UUID leaseToken, Map<String, Object> evidence) {
		Instant now = now();
		int updated = jdbc.update("""
			UPDATE external_api_sync_jobs
			SET job_status = 'SUCCEEDED', collection_complete = true, completion_evidence_json = CAST(:evidence AS jsonb),
			    completed_at = :now, lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL,
			    error_code = NULL, error_message = NULL, updated_at = :now
			WHERE id = :id AND lease_token = :token AND job_status = 'PROCESSING'
			""", new MapSqlParameterSource().addValue("id", jobId).addValue("token", leaseToken)
			.addValue("evidence", envelope(evidence)).addValue("now", ts(now)));
		if (updated == 1) {
			jdbc.update("""
				UPDATE company_source_connections c
				SET connection_status = 'ACTIVE', last_success_at = :now, last_attempt_at = :now,
				    last_error_code = NULL, updated_at = :now
				FROM external_api_sync_jobs j
				WHERE j.id = :id AND c.id = j.company_source_connection_id
				""", new MapSqlParameterSource().addValue("id", jobId).addValue("now", ts(now)));
		}
		return updated == 1;
	}

	/**
	 * 실패 기록. 재시도 가능하고 시도 수가 남았으면 대기 후 QUEUED, 아니면 FAILED(046 ERROR). 점유를 잃었으면 false.
	 */
	@Transactional
	public boolean fail(UUID jobId, UUID leaseToken, String errorCode, String errorMessage, boolean retryable) {
		Instant now = now();
		Map<String, Object> job = jdbc.queryForList("""
			SELECT attempt_count, max_attempts FROM external_api_sync_jobs
			WHERE id = :id AND lease_token = :token AND job_status = 'PROCESSING'
			FOR UPDATE
			""", new MapSqlParameterSource().addValue("id", jobId).addValue("token", leaseToken))
			.stream().findFirst().orElse(null);
		if (job == null) {
			return false;
		}
		int attempts = ((Number) job.get("attempt_count")).intValue();
		boolean retry = retryable && attempts < ((Number) job.get("max_attempts")).intValue();
		jdbc.update("""
			UPDATE external_api_sync_jobs
			SET job_status = :status, next_retry_at = :retryAt, completed_at = :completedAt,
			    error_code = :code, error_message = :message,
			    lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL, updated_at = :now
			WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", jobId).addValue("status", retry ? "QUEUED" : "FAILED")
			.addValue("retryAt", retry ? ts(now.plus(properties.backoffAfter(attempts))) : null)
			.addValue("completedAt", retry ? null : ts(now)).addValue("code", errorCode)
			.addValue("message", truncate(errorMessage)).addValue("now", ts(now)));
		jdbc.update("""
			UPDATE company_source_connections c
			SET last_attempt_at = :now, last_error_code = :code,
			    connection_status = CASE WHEN :terminal THEN 'ERROR' ELSE c.connection_status END, updated_at = :now
			FROM external_api_sync_jobs j
			WHERE j.id = :id AND c.id = j.company_source_connection_id
			""", new MapSqlParameterSource().addValue("id", jobId).addValue("now", ts(now))
			.addValue("code", errorCode).addValue("terminal", !retry));
		return true;
	}

	/**
	 * 점유 시간이 지난 PROCESSING 기업 수집 작업을 되돌린다(작업자 중단 대비). 시도 수가 남으면 바로 QUEUED, 아니면 FAILED.
	 * 공고 수집(NOTICE) 작업은 `notice` 모듈이 관리하므로 건드리지 않는다.
	 *
	 * @return 되돌린 작업 수
	 */
	@Transactional
	public int recoverExpiredLeases() {
		Instant now = now();
		return jdbc.update("""
			UPDATE external_api_sync_jobs
			SET job_status = CASE WHEN attempt_count < max_attempts THEN 'QUEUED' ELSE 'FAILED' END,
			    next_retry_at = CASE WHEN attempt_count < max_attempts THEN CAST(:now AS timestamptz) END,
			    completed_at = CASE WHEN attempt_count < max_attempts THEN NULL ELSE CAST(:now AS timestamptz) END,
			    error_code = :code, error_message = '작업 점유 시간이 지났습니다.',
			    lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL, updated_at = :now
			WHERE job_type = 'COMPANY' AND job_status = 'PROCESSING' AND lease_expires_at <= :now
			""", new MapSqlParameterSource().addValue("now", ts(now)).addValue("code", LEASE_EXPIRED));
	}

	/**
	 * 기업의 작업 중 scope_json이 주어진 값을 포함하는 것(jsonb @>). 등록 순서대로.
	 */
	@Transactional(readOnly = true)
	public List<JobSummary> findCompanyJobs(UUID companyId, Map<String, Object> scopeContains) {
		return jdbc.query(SUMMARY_SELECT + """
			WHERE c.company_id = :companyId AND j.scope_json @> CAST(:scope AS jsonb)
			ORDER BY j.requested_at, j.id
			""", new MapSqlParameterSource().addValue("companyId", companyId)
			.addValue("scope", json(scopeContains)), this::summaryRow);
	}

	/**
	 * 기업의 진행 중인 작업(QUEUED·PROCESSING). 재시도 대기 중인 작업도 QUEUED라 포함된다.
	 */
	@Transactional(readOnly = true)
	public List<JobSummary> findActiveCompanyJobs(UUID companyId) {
		return jdbc.query(SUMMARY_SELECT + """
			WHERE c.company_id = :companyId AND j.job_status IN ('QUEUED', 'PROCESSING')
			ORDER BY j.requested_at, j.id
			""", new MapSqlParameterSource("companyId", companyId), this::summaryRow);
	}

	private JobSummary summaryRow(ResultSet rs, int rowNum) throws SQLException {
		return new JobSummary(rs.getObject("id", UUID.class), rs.getString("source_system"),
			rs.getString("domain_code"), jsonMapper.readValue(rs.getString("scope"), MAP), rs.getString("job_status"),
			rs.getInt("attempt_count"), instant(rs.getTimestamp("requested_at")),
			instant(rs.getTimestamp("started_at")), instant(rs.getTimestamp("completed_at")),
			rs.getString("error_code"), withoutVersion(rs.getString("checkpoint")));
	}

	private static Instant instant(Timestamp timestamp) {
		return timestamp == null ? null : timestamp.toInstant();
	}

	private UUID ensureConnection(UUID companyId, String sourceSystem, String domainCode) {
		MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", IdGenerator.newId())
			.addValue("companyId", companyId).addValue("source", sourceSystem).addValue("domain", domainCode);
		jdbc.update("""
			INSERT INTO company_source_connections (id, company_id, source_system, domain_code, connection_status,
			    collection_scope_json)
			VALUES (:id, :companyId, :source, :domain, 'ACTIVE', '{}'::jsonb)
			ON CONFLICT (company_id, source_system, domain_code) DO NOTHING
			""", params);
		return jdbc.queryForObject("""
			SELECT id FROM company_source_connections
			WHERE company_id = :companyId AND source_system = :source AND domain_code = :domain
			""", params, UUID.class);
	}

	private SyncJob jobRow(ResultSet rs, int rowNum) throws SQLException {
		return new SyncJob(rs.getObject("id", UUID.class), rs.getObject("company_source_connection_id", UUID.class),
			rs.getObject("company_id", UUID.class), rs.getString("source_system"), rs.getString("domain_code"),
			jsonMapper.readValue(rs.getString("scope"), MAP), withoutVersion(rs.getString("checkpoint")),
			rs.getInt("attempt_count"), rs.getInt("max_attempts"), rs.getObject("lease_token", UUID.class));
	}

	private Map<String, Object> withoutVersion(String json) {
		Map<String, Object> map = new LinkedHashMap<>(jsonMapper.readValue(json, MAP));
		map.remove("schema_version");
		return map;
	}

	// 047 checkpoint·criteria·evidence는 schema_version 1 봉투(fn_check_collection_envelope_json)
	private String envelope(Map<String, Object> body) {
		Map<String, Object> map = new LinkedHashMap<>(body);
		map.put("schema_version", 1);
		return json(map);
	}

	private String json(Map<String, Object> body) {
		return jsonMapper.writeValueAsString(body);
	}

	private static String truncate(String message) {
		return message == null || message.length() <= 1000 ? message : message.substring(0, 1000);
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}

	private static Timestamp ts(Instant instant) {
		return Timestamp.from(instant);
	}

	/**
	 * @param scope              수집 범위(scope_json, 등록 후 불변). 예: {"bizno":"1234567890"}
	 * @param completionCriteria 완료 기준(completion_criteria_json). 예: {"periodFrom":"2023-01-01"}
	 * @param idempotencyKey     같은 요청의 중복 등록을 막는 키. 예: "profile-sync:{syncId}:G2B:AWARD"
	 */
	public record EnqueueCommand(UUID companyId, String sourceSystem, String domainCode, Map<String, Object> scope,
								 Map<String, Object> completionCriteria, String idempotencyKey) {

		public EnqueueCommand {
			scope = Map.copyOf(scope);
			completionCriteria = Map.copyOf(completionCriteria);
		}
	}

	/**
	 * @param created 새로 만들었으면 true, 같은 멱등 키의 기존 작업이면 false
	 */
	public record Enqueued(UUID jobId, boolean created) {
	}

	/**
	 * 상태 조회용 작업 요약(점유 토큰 등 실행 정보 제외).
	 *
	 * @param jobStatus    d_job_status(QUEUED·PROCESSING·SUCCEEDED·FAILED·CANCELLED). 재시도 대기는 QUEUED
	 * @param attemptCount 시작된 시도 수. 0이면 아직 한 번도 시작하지 않았다
	 * @param checkpoint   마지막 진행 위치(schema_version 제외). 기간 수집기는 끝까지 못 받은 기간을 여기서 알 수 있다
	 */
	public record JobSummary(UUID id, String sourceSystem, String domainCode, Map<String, Object> scope,
							 String jobStatus, int attemptCount, Instant requestedAt, Instant startedAt,
							 Instant completedAt, String errorCode, Map<String, Object> checkpoint) {
	}
}
