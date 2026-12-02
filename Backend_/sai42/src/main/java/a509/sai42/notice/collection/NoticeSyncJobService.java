package a509.sai42.notice.collection;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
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
 * 공고 외부 API 수집 작업(ERD 047, job_type NOTICE) 등록·선점·점유 갱신·실패 기록·만료 점유 회수.
 *
 * <ul>
 *   <li>모든 SQL이 {@code job_type = 'NOTICE'}로 한정한다. BE1 COMPANY 작업은 등록·선점·갱신·실패·회수 대상이 아니다.</li>
 *   <li>등록: {@code source_system = G2B}, 046 연결 없음. 완료 기준과 첫 진행 위치를 ERD 5.2.2 구조로 만든다
 *       (PAGE, next_page_no=1, committed 수 0, request_fingerprint = 범위·완료 기준의 SHA-256).
 *       같은 멱등 키·같은 내용이면 기존 작업을 돌려주고, 내용이 다르거나 COMPANY 작업이 쓴 키면 409 IDEMPOTENCY_KEY_REUSED.</li>
 *   <li>선점: 도메인별로 {@code FOR UPDATE SKIP LOCKED}로 잡고 시도 수 +1, 새 점유 토큰·만료 시각을 준다.
 *       동시에 선점해도 한 작업은 한 작업자만 가져간다.</li>
 *   <li>점유 갱신·실패 기록: 점유 토큰이 같고 PROCESSING이며 아직 만료 전일 때만 반영한다. 이전 점유의 토큰은 거절된다.
 *       만료된 점유는 회수가 맡는다.</li>
 *   <li>실패 기록·만료 점유 회수: 재시도할 수 있고 시도 수가 남으면 QUEUED, 아니면 FAILED.
 *       진행 위치는 그대로 두고 {@code collection_complete}는 바꾸지 않는다.</li>
 * </ul>
 *
 * <p>진행 위치 전진({@link #commitPage})은 호출한 트랜잭션에 참여한다(REQUIRED). 실행기는 같은 트랜잭션에서 002 등록을 먼저 하고
 * 기대 checkpoint가 같을 때만 전진시키므로, 전진이 거절되면 등록까지 함께 롤백된다(ERD 5.2.2 페이지 커밋 원칙).
 * 완료({@link #complete})는 {@code sp_complete_collection}에 해당하며 완료 증거({@link CollectionCompletionEvidence}: 미처리 0·
 * 미반영 쓰기 0·필요 outbox 등록 완료)가 있을 때만 SUCCEEDED·{@code collection_complete = true}로 바꾼다.
 * 2026-11-03 현재 이 메서드를 부르는 경로는 없다(003 적재·outbox 등록 단계가 붙은 뒤 실행기가 부른다). 외부 호출은 이 서비스 밖에서 트랜잭션 없이 하고({@link NoticePageFetcher}),
 * 호출 기록은 {@code ApiCallRequest.syncJobId}에 작업 ID를 넣어 연결한다.</p>
 *
 * <p>BE1 공통 {@code SyncJobService}와 같은 SQL 패턴을 따르되 별도 클래스다. 공통 서비스의 선점·회수는
 * {@code job_type = 'COMPANY'}로 한정되어 있어(backend 반영분 확인, 2026-11-03) 두 실행자가 같은 작업을 가져가지 않는다.</p>
 */
@Service
public class NoticeSyncJobService {

	static final String SOURCE_SYSTEM = "G2B";
	static final String LEASE_EXPIRED = "LEASE_EXPIRED";
	private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
	};

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	public NoticeSyncJobService(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper, Clock clock) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	@Transactional
	public Enqueued enqueue(EnqueueCommand command) {
		Objects.requireNonNull(command, "command");
		Map<String, Object> criteriaBody = envelopeBody(command.criteria().toJson());
		String scope = json(command.scope());
		String criteria = json(criteriaBody);
		String checkpoint = json(initialCheckpoint(command.scope(), criteriaBody));
		MapSqlParameterSource params = new MapSqlParameterSource()
			.addValue("id", IdGenerator.newId()).addValue("source", SOURCE_SYSTEM)
			.addValue("domain", command.domainCode()).addValue("scope", scope)
			.addValue("key", command.idempotencyKey()).addValue("maxAttempts", command.maxAttempts())
			.addValue("now", ts(now())).addValue("criteria", criteria).addValue("checkpoint", checkpoint);
		List<UUID> created = jdbc.queryForList("""
			INSERT INTO external_api_sync_jobs (id, job_type, source_system, domain_code, scope_json, idempotency_key,
			    job_status, attempt_count, max_attempts, requested_at, collection_complete, checkpoint_json,
			    completion_criteria_json)
			VALUES (:id, 'NOTICE', :source, :domain, CAST(:scope AS jsonb), :key, 'QUEUED', 0, :maxAttempts, :now, false,
			        CAST(:checkpoint AS jsonb), CAST(:criteria AS jsonb))
			ON CONFLICT (idempotency_key) DO NOTHING
			RETURNING id
			""", params, UUID.class);
		if (!created.isEmpty()) {
			return new Enqueued(created.getFirst(), true);
		}
		// 같은 키의 기존 작업은 NOTICE이고 등록 내용이 같을 때만 그대로 돌려준다
		List<UUID> same = jdbc.queryForList("""
			SELECT id FROM external_api_sync_jobs
			WHERE idempotency_key = :key AND job_type = 'NOTICE' AND source_system = :source AND domain_code = :domain
			  AND scope_json = CAST(:scope AS jsonb) AND completion_criteria_json = CAST(:criteria AS jsonb)
			  AND max_attempts = :maxAttempts
			""", params, UUID.class);
		if (same.isEmpty()) {
			throw new BusinessException(CommonErrorCode.IDEMPOTENCY_KEY_REUSED);
		}
		return new Enqueued(same.getFirst(), false);
	}

	/**
	 * 도메인의 실행할 작업을 최대 limit건 가져간다(대기 시각이 지난 QUEUED, 시도 수가 남은 것만). 먼저 등록된 것부터.
	 */
	@Transactional
	public List<NoticeSyncJob> claim(String domainCode, String owner, int limit, Duration lease) {
		requireText(domainCode, "domainCode");
		requireText(owner, "owner");
		if (limit <= 0) {
			throw new IllegalArgumentException("limit은 1 이상이어야 합니다.");
		}
		requirePositive(lease, "lease");
		Instant now = now();
		return jdbc.query("""
			WITH picked AS (
			    SELECT id FROM external_api_sync_jobs
			    WHERE job_type = 'NOTICE' AND domain_code = :domain AND job_status = 'QUEUED'
			      AND (next_retry_at IS NULL OR next_retry_at <= :now) AND attempt_count < max_attempts
			    ORDER BY requested_at, id
			    FOR UPDATE SKIP LOCKED
			    LIMIT :limit),
			claimed AS (
			    UPDATE external_api_sync_jobs j
			    SET job_status = 'PROCESSING', attempt_count = j.attempt_count + 1,
			        started_at = COALESCE(j.started_at, :now), next_retry_at = NULL,
			        lease_owner = :owner, lease_token = gen_random_uuid(), lease_expires_at = :expires,
			        updated_at = :now
			    FROM picked
			    WHERE j.id = picked.id
			    RETURNING j.id, j.source_system, j.domain_code, j.scope_json::text AS scope,
			              j.completion_criteria_json::text AS criteria, j.checkpoint_json::text AS checkpoint,
			              j.attempt_count, j.max_attempts, j.lease_token, j.lease_expires_at, j.requested_at)
			SELECT * FROM claimed ORDER BY requested_at, id
			""", new MapSqlParameterSource().addValue("domain", domainCode).addValue("now", ts(now))
			.addValue("limit", limit).addValue("owner", owner).addValue("expires", ts(now.plus(lease))), this::jobRow);
	}

	/**
	 * 점유를 연장한다. 토큰이 다르거나(이전 점유), PROCESSING이 아니거나, 이미 만료됐으면 false.
	 */
	@Transactional
	public boolean renewLease(UUID jobId, UUID leaseToken, Duration lease) {
		Objects.requireNonNull(jobId, "jobId");
		Objects.requireNonNull(leaseToken, "leaseToken");
		requirePositive(lease, "lease");
		Instant now = now();
		return jdbc.update("""
			UPDATE external_api_sync_jobs
			SET lease_expires_at = :expires, updated_at = :now
			WHERE id = :id AND job_type = 'NOTICE' AND lease_token = :token AND job_status = 'PROCESSING'
			  AND lease_expires_at > :now
			""", new MapSqlParameterSource().addValue("id", jobId).addValue("token", leaseToken)
			.addValue("now", ts(now)).addValue("expires", ts(now.plus(lease)))) == 1;
	}

	/**
	 * 같은 도메인·수집 정책에서 끝까지 관측한 작업들의 고정 조회 종료 시각 중 가장 늦은 값(정기 수집이 이어 받을 기준).
	 * SUCCEEDED 작업과, 관측은 끝났지만 완료 기준 미충족으로 닫힌 작업({@code observedErrorCode})을 센다.
	 * 재시도 대기·진행 중·최종 실패 작업은 범위를 덮은 것이 아니므로 세지 않는다.
	 */
	@Transactional(readOnly = true)
	public Optional<Instant> latestCoveredInquiryTo(String domainCode, String policyVersion, String observedErrorCode) {
		requireText(domainCode, "domainCode");
		requireText(policyVersion, "policyVersion");
		requireText(observedErrorCode, "observedErrorCode");
		Timestamp latest = jdbc.queryForObject("""
			SELECT max(CAST(completion_criteria_json ->> 'inquiry_to' AS timestamptz))
			FROM external_api_sync_jobs
			WHERE job_type = 'NOTICE' AND domain_code = :domain
			  AND completion_criteria_json ->> 'policy_version' = :policy
			  AND (job_status = 'SUCCEEDED' OR (job_status = 'FAILED' AND error_code = :code))
			""", new MapSqlParameterSource().addValue("domain", domainCode).addValue("policy", policyVersion)
			.addValue("code", observedErrorCode), Timestamp.class);
		return Optional.ofNullable(latest).map(Timestamp::toInstant);
	}

	/**
	 * 페이지 커밋의 진행 위치 전진. 호출한 트랜잭션(페이지 적재와 같은 트랜잭션)에 참여한다. 토큰이 같고 PROCESSING이며 만료 전이고
	 * 현재 checkpoint가 {@code expected}와 같을 때만 {@code next}로 바꾸고 점유를 연장한다. 아니면 false(호출자가 롤백).
	 *
	 * @param expected 선점 시 읽은 진행 위치(schema_version 제외)
	 * @param next     전진한 진행 위치(schema_version 제외). ERD 5.2.2 구조여야 한다
	 */
	@Transactional
	public boolean commitPage(UUID jobId, UUID leaseToken, Map<String, Object> expected, Map<String, Object> next,
		Duration lease) {
		Objects.requireNonNull(jobId, "jobId");
		Objects.requireNonNull(leaseToken, "leaseToken");
		Objects.requireNonNull(expected, "expected");
		Objects.requireNonNull(next, "next");
		requirePositive(lease, "lease");
		Instant now = now();
		return jdbc.update("""
			UPDATE external_api_sync_jobs
			SET checkpoint_json = CAST(:next AS jsonb), lease_expires_at = :expires, updated_at = :now
			WHERE id = :id AND job_type = 'NOTICE' AND lease_token = :token AND job_status = 'PROCESSING'
			  AND lease_expires_at > :now AND checkpoint_json = CAST(:expected AS jsonb)
			""", new MapSqlParameterSource().addValue("id", jobId).addValue("token", leaseToken)
			.addValue("next", json(envelopeBody(next))).addValue("expected", json(envelopeBody(expected)))
			.addValue("now", ts(now)).addValue("expires", ts(now.plus(lease)))) == 1;
	}

	/**
	 * 수집 완료(ERD 5.2.2 {@code sp_complete_collection}). 토큰이 같고 PROCESSING이며 만료 전일 때만 SUCCEEDED·
	 * {@code collection_complete = true}·완료 증거·완료 시각을 원자적으로 기록하고 점유를 놓는다. 아니면 false.
	 * 완료 증거의 미처리 0·미반영 쓰기 0·outbox 등록 완료는 {@link CollectionCompletionEvidence} 생성 시 검사된다.
	 */
	@Transactional
	public boolean complete(UUID jobId, UUID leaseToken, CollectionCompletionEvidence evidence) {
		Objects.requireNonNull(jobId, "jobId");
		Objects.requireNonNull(leaseToken, "leaseToken");
		Objects.requireNonNull(evidence, "evidence");
		Instant now = now();
		return jdbc.update("""
			UPDATE external_api_sync_jobs
			SET job_status = 'SUCCEEDED', collection_complete = true, completion_evidence_json = CAST(:evidence AS jsonb),
			    completed_at = :now, lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL,
			    error_code = NULL, error_message = NULL, updated_at = :now
			WHERE id = :id AND job_type = 'NOTICE' AND lease_token = :token AND job_status = 'PROCESSING'
			  AND lease_expires_at > :now
			""", new MapSqlParameterSource().addValue("id", jobId).addValue("token", leaseToken)
			.addValue("evidence", json(envelopeBody(evidence.toJson()))).addValue("now", ts(now))) == 1;
	}

	/**
	 * 이번 시도의 실패를 기록하고 점유를 놓는다. 재시도할 수 있고 시도 수가 남으면 retryDelay 뒤 QUEUED, 아니면 FAILED.
	 * 진행 위치·{@code collection_complete}는 바꾸지 않는다. 재시도 대기 시간의 운영값은 정해지지 않아 호출한 쪽이 넘긴다.
	 *
	 * @return 반영 결과. 토큰이 다르거나 PROCESSING이 아니거나 이미 만료됐으면 {@link FailOutcome#LEASE_REJECTED}
	 */
	@Transactional
	public FailOutcome fail(UUID jobId, UUID leaseToken, String errorCode, String errorMessage, boolean retryable,
		Duration retryDelay) {
		Objects.requireNonNull(jobId, "jobId");
		Objects.requireNonNull(leaseToken, "leaseToken");
		requireText(errorCode, "errorCode");
		requirePositive(retryDelay, "retryDelay");
		Instant now = now();
		List<String> status = jdbc.queryForList("""
			UPDATE external_api_sync_jobs
			SET job_status = CASE WHEN CAST(:retryable AS boolean) AND attempt_count < max_attempts THEN 'QUEUED' ELSE 'FAILED' END,
			    next_retry_at = CASE WHEN CAST(:retryable AS boolean) AND attempt_count < max_attempts
			        THEN CAST(:retryAt AS timestamptz) END,
			    completed_at = CASE WHEN CAST(:retryable AS boolean) AND attempt_count < max_attempts
			        THEN NULL ELSE CAST(:now AS timestamptz) END,
			    error_code = :code, error_message = :message,
			    lease_owner = NULL, lease_token = NULL, lease_expires_at = NULL, updated_at = :now
			WHERE id = :id AND job_type = 'NOTICE' AND lease_token = :token AND job_status = 'PROCESSING'
			  AND lease_expires_at > :now
			RETURNING job_status
			""", new MapSqlParameterSource().addValue("id", jobId).addValue("token", leaseToken)
			.addValue("retryable", retryable).addValue("retryAt", ts(now.plus(retryDelay)))
			.addValue("now", ts(now)).addValue("code", errorCode).addValue("message", errorMessage), String.class);
		if (status.isEmpty()) {
			return FailOutcome.LEASE_REJECTED;
		}
		return "QUEUED".equals(status.getFirst()) ? FailOutcome.REQUEUED : FailOutcome.FAILED;
	}

	/**
	 * 점유 시간이 지난 NOTICE PROCESSING 작업을 되돌린다(작업자 중단 대비). 시도 수가 남으면 바로 QUEUED, 아니면 FAILED.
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
			WHERE job_type = 'NOTICE' AND job_status = 'PROCESSING' AND lease_expires_at <= :now
			""", new MapSqlParameterSource().addValue("now", ts(now)).addValue("code", LEASE_EXPIRED));
	}

	private NoticeSyncJob jobRow(ResultSet rs, int rowNum) throws SQLException {
		return new NoticeSyncJob(rs.getObject("id", UUID.class), rs.getString("source_system"),
			rs.getString("domain_code"), jsonMapper.readValue(rs.getString("scope"), MAP),
			NoticeCollectionCriteria.fromJson(jsonMapper.readValue(rs.getString("criteria"), MAP)),
			withoutVersion(rs.getString("checkpoint")), rs.getInt("attempt_count"), rs.getInt("max_attempts"),
			rs.getObject("lease_token", UUID.class), rs.getTimestamp("lease_expires_at").toInstant());
	}

	/**
	 * ERD 5.2.2 생성 시 진행 위치: PAGE의 next_page_no=1, committed 수 0, 호출·스냅숏·커밋 시각 없음.
	 */
	private Map<String, Object> initialCheckpoint(Map<String, Object> scope, Map<String, Object> criteria) {
		Map<String, Object> position = new LinkedHashMap<>();
		position.put("mode", "PAGE");
		position.put("next_page_no", 1);
		Map<String, Object> checkpoint = new LinkedHashMap<>();
		checkpoint.put("request_fingerprint", fingerprint(scope, criteria));
		checkpoint.put("last_committed_api_call_id", null);
		checkpoint.put("committed_pages", 0);
		checkpoint.put("committed_records", 0);
		checkpoint.put("unresolved_records", 0);
		checkpoint.put("position", position);
		checkpoint.put("source_snapshot_token", null);
		checkpoint.put("committed_at", null);
		return envelopeBody(checkpoint);
	}

	/**
	 * 범위와 완료 기준(schema_version 포함)을 키 정렬 JSON으로 만든 SHA-256(소문자 hex). 둘 다 등록 후 바뀌지 않는다.
	 */
	String fingerprint(Map<String, Object> scope, Map<String, Object> criteria) {
		Map<String, Object> request = new LinkedHashMap<>();
		request.put("completion_criteria", criteria);
		request.put("scope", scope);
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
				.digest(json(sorted(request)).getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Object sorted(Object value) {
		if (value instanceof Map<?, ?> map) {
			Map<String, Object> sorted = new TreeMap<>();
			map.forEach((key, child) -> sorted.put(String.valueOf(key), sorted(child)));
			return sorted;
		}
		if (value instanceof List<?> list) {
			return list.stream().map(NoticeSyncJobService::sorted).toList();
		}
		return value;
	}

	private Map<String, Object> withoutVersion(String json) {
		Map<String, Object> map = new LinkedHashMap<>(jsonMapper.readValue(json, MAP));
		map.remove("schema_version");
		return map;
	}

	// 047 checkpoint·criteria·evidence는 schema_version 1 봉투(fn_check_collection_envelope_json)
	private static Map<String, Object> envelopeBody(Map<String, Object> body) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("schema_version", 1);
		map.putAll(body);
		return map;
	}

	private String json(Object body) {
		return jsonMapper.writeValueAsString(body);
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}

	private static Timestamp ts(Instant instant) {
		return Timestamp.from(instant);
	}

	private static void requireText(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(name + "은(는) 비어 있을 수 없습니다.");
		}
	}

	private static void requirePositive(Duration duration, String name) {
		if (duration == null || duration.isNegative() || duration.isZero()) {
			throw new IllegalArgumentException(name + "는 0보다 커야 합니다.");
		}
	}

	/**
	 * @param domainCode     수집 도메인(047 domain_code). NOTICE 값 사전은 정해지지 않아 호출한 쪽이 넘긴다
	 * @param scope          수집 범위(scope_json, 등록 후 불변)
	 * @param criteria       완료 기준(completion_criteria_json, 등록 후 불변)
	 * @param idempotencyKey 같은 요청의 중복 등록을 막는 키
	 * @param maxAttempts    최대 시도 수(1 이상). 공고 수집의 운영값은 정해지지 않아 호출한 쪽이 넘긴다
	 */
	public record EnqueueCommand(String domainCode, Map<String, Object> scope, NoticeCollectionCriteria criteria,
								 String idempotencyKey, int maxAttempts) {

		public EnqueueCommand {
			requireText(domainCode, "domainCode");
			requireText(idempotencyKey, "idempotencyKey");
			Objects.requireNonNull(criteria, "criteria");
			if (!SOURCE_SYSTEM.equals(criteria.sourceSystem())) {
				throw new IllegalArgumentException("공고 수집 작업의 원천은 " + SOURCE_SYSTEM + "입니다.");
			}
			if (maxAttempts <= 0) {
				throw new IllegalArgumentException("maxAttempts는 1 이상이어야 합니다.");
			}
			scope = Map.copyOf(scope);
		}
	}

	/**
	 * @param created 새로 만들었으면 true, 같은 멱등 키의 기존 작업이면 false
	 */
	public record Enqueued(UUID jobId, boolean created) {
	}

	public enum FailOutcome {

		/** 재시도 대기(QUEUED)로 되돌렸다 */
		REQUEUED,

		/** 더 시도하지 않는다(FAILED) */
		FAILED,

		/** 이번 점유가 아니어서(토큰 불일치·만료·PROCESSING 아님) 반영하지 않았다 */
		LEASE_REJECTED
	}
}
