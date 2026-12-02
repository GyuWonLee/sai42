package a509.sai42.company.document.processing;

import static a509.sai42.company.document.processing.DocumentProcessingRepository.indexLease;
import static a509.sai42.company.document.processing.DocumentProcessingRepository.ts;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.document.processing.DocumentProcessingRepository.IndexTarget;

/**
 * 기업 문서 색인 전용 재파싱(075 index_refresh_*, 상태 REFRESHING). 색인이 참조하는 AI 파싱 결과가 만료되기 전에, 077 시도를
 * 만들지 않고 같은 파일을 다시 파싱해 새 결과로 다시 등록한다. 문서 처리 상태·확인 결과·GMS는 건드리지 않는다.
 * <ul>
 *   <li>번호: 일반 처리와 같은 075 ai_attempt_seq에서 1 올려 받는다(AI는 기존 최댓값보다 큰 번호만 새 작업으로 받는다)</li>
 *   <li>점유: 재파싱 중인 동안 index_next_retry_at이 점유 만료·다음 확인 시각이고, 결과는 상태가 REFRESHING이고 그 값이 그대로일
 *       때만 쓴다. 그사이 문서 삭제(DELETE_PENDING)나 새 파싱 결과(QUEUED)가 생기면 재파싱 결과는 버려진다</li>
 *   <li>실패 수(index_refresh_failures): 등록이 만료·옛 작업으로 재파싱을 시작할 때와 재파싱이 실패할 때 늘고, 등록에 성공하거나
 *       새 파싱 결과가 생기면 0이 된다. 상한에 닿으면 멈춘다</li>
 * </ul>
 */
@Repository
class DocumentIndexRefreshRepository {

	/**
	 * 재파싱 칸을 비운다. REFRESHING이 아닌 상태로 바꾸는 모든 갱신에 붙인다(ck_documents_index_refresh: 재파싱 중일 때만 칸이 찬다).
	 * 문서 삭제(DocumentRepository.markDocumentDeleted)는 다른 패키지라 같은 네 칸을 직접 비운다.
	 */
	static final String CLEAR_REFRESH = """
		index_refresh_service_job_id = NULL, index_refresh_attempt_no = NULL, index_refresh_ai_job_id = NULL,
		    index_refresh_started_at = NULL""";

	// 재파싱 시작: 문서별 번호를 1 올려 받고 새 serviceJobId로 REFRESHING이 된다(같은 행 갱신 안에서는 옛 ai_attempt_seq를 본다)
	private static final String START_REFRESH = """
		ai_attempt_seq = ai_attempt_seq + 1, index_status = 'REFRESHING', index_refresh_service_job_id = gen_random_uuid(),
		    index_refresh_attempt_no = ai_attempt_seq + 1, index_refresh_ai_job_id = NULL, index_refresh_started_at = :now""";

	// 재파싱 점유가 그대로일 때만 쓴다
	private static final String LEASED = "id = :id AND index_status = 'REFRESHING' AND index_next_retry_at = :leaseUntil";

	// 점유한 문서의 재파싱 정보와 파일(076)
	private static final String TARGET = """
		RETURNING d.id, d.company_id, d.content_version, d.company_file_object_id, d.original_name,
		          d.index_refresh_service_job_id, d.index_refresh_attempt_no, d.index_refresh_ai_job_id,
		          d.index_refresh_started_at
		)
		SELECT c.*, f.storage_uri, f.byte_size, f.file_format, f.content_hash
		FROM claimed c JOIN company_file_objects f ON f.id = c.company_file_object_id
		""";

	private final NamedParameterJdbcTemplate jdbc;

	DocumentIndexRefreshRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 등록이 만료(410)·옛 작업(409 STALE)으로 거절된 문서를 바로 재파싱으로 넘긴다(같은 AI 작업으로 다시 등록하지 않는다).
	 *
	 * @return 넘겼으면 true. 점유를 잃었거나 실패 상한이면 false
	 */
	boolean startFromRegistration(IndexTarget target, String errorCode, Instant now, int maxFailures) {
		return jdbc.update("UPDATE company_documents SET " + START_REFRESH + """
			, index_refresh_failures = index_refresh_failures + 1, index_next_retry_at = :now, index_last_error = :code
			WHERE id = :id AND index_status = 'PROCESSING' AND index_next_retry_at = :leaseUntil
			  AND index_refresh_failures < :max
			""", indexLease(target).addValue("now", ts(now)).addValue("code", errorCode).addValue("max", maxFailures)) == 1;
	}

	/**
	 * 만료가 다가온(refreshFrom 이전에 만료되는) 등록 완료 문서를 점유해 재파싱을 시작한다. 만료가 이른 것부터. 지운 문서는 잡지
	 * 않는다.
	 */
	List<RefreshTarget> claimToStart(Instant now, Instant refreshFrom, Instant leaseUntil, int maxFailures, int limit) {
		return claim("""
			WITH due AS (
			    SELECT d.id FROM company_documents d
			    WHERE d.index_status = 'READY' AND d.document_status <> 'DELETED' AND d.index_refresh_failures < :max
			      AND (d.index_expires_at IS NULL OR d.index_expires_at <= :refreshFrom)
			      AND (d.index_next_retry_at IS NULL OR d.index_next_retry_at <= :now)
			    ORDER BY d.index_expires_at NULLS FIRST, d.id
			    LIMIT :limit
			    FOR UPDATE OF d SKIP LOCKED
			), claimed AS (
			    UPDATE company_documents d SET %s, index_next_retry_at = :leaseUntil
			    FROM due WHERE d.id = due.id
			""".formatted(START_REFRESH), now, leaseUntil, limit,
			new MapSqlParameterSource("refreshFrom", ts(refreshFrom)).addValue("max", maxFailures));
	}

	/** 재파싱 중이고 확인할 때가 된 문서를 다시 점유한다(접수 전이면 접수, 접수했으면 끝났는지 확인). */
	List<RefreshTarget> claimToCheck(Instant now, Instant leaseUntil, int limit) {
		return claim("""
			WITH due AS (
			    SELECT d.id FROM company_documents d
			    WHERE d.index_status = 'REFRESHING' AND d.index_next_retry_at <= :now
			    ORDER BY d.index_next_retry_at, d.id
			    LIMIT :limit
			    FOR UPDATE OF d SKIP LOCKED
			), claimed AS (
			    UPDATE company_documents d SET index_next_retry_at = :leaseUntil
			    FROM due WHERE d.id = due.id
			""", now, leaseUntil, limit, new MapSqlParameterSource());
	}

	private List<RefreshTarget> claim(String due, Instant now, Instant leaseUntil, int limit, MapSqlParameterSource params) {
		return jdbc.query(due + TARGET, params.addValue("now", ts(now)).addValue("leaseUntil", ts(leaseUntil))
			.addValue("limit", limit), (rs, rowNum) -> new RefreshTarget(rs.getObject("id", UUID.class),
			rs.getObject("company_id", UUID.class), rs.getLong("content_version"),
			rs.getObject("index_refresh_service_job_id", UUID.class), rs.getInt("index_refresh_attempt_no"),
			rs.getString("index_refresh_ai_job_id"), rs.getTimestamp("index_refresh_started_at").toInstant(),
			rs.getString("storage_uri"), rs.getLong("byte_size"), rs.getString("file_format"), rs.getString("content_hash"),
			rs.getString("original_name"), leaseUntil));
	}

	/** 접수했다: AI 작업 ID를 남기고 nextCheck에 확인한다. */
	boolean recordSubmitted(RefreshTarget target, String aiJobId, Instant nextCheck) {
		return jdbc.update("""
			UPDATE company_documents SET index_refresh_ai_job_id = :aiJobId, index_next_retry_at = :next WHERE
			""" + LEASED, lease(target).addValue("aiJobId", aiJobId).addValue("next", ts(nextCheck))) == 1;
	}

	/** 아직 처리 중이거나 잠시 연결이 안 됐다: at에 다시 확인한다(실패로 세지 않는다). */
	boolean reschedule(RefreshTarget target, Instant at) {
		return jdbc.update("UPDATE company_documents SET index_next_retry_at = :at WHERE " + LEASED,
			lease(target).addValue("at", ts(at))) == 1;
	}

	/** 재파싱이 끝났다: 그 작업을 색인 대상으로 두고 등록 대기(QUEUED)로 넘긴다. */
	boolean complete(RefreshTarget target, Instant now) {
		return jdbc.update("""
			UPDATE company_documents
			SET index_status = 'QUEUED', index_next_retry_at = :now, index_last_error = NULL,
			    index_source_ai_job_id = index_refresh_ai_job_id, index_source_attempt_no = index_refresh_attempt_no,
			""" + CLEAR_REFRESH + " WHERE index_refresh_ai_job_id IS NOT NULL AND " + LEASED,
			lease(target).addValue("now", ts(now))) == 1;
	}

	/**
	 * 재파싱이 실패했다: 실패 수를 늘린다. 상한에 닿으면 멈추고(FAILED, 다음 시도 없음), 아니면 지금 색인이 아직 유효하면 READY로,
	 * 이미 만료됐으면 FAILED로 두고 retryAt에 다시 한다(FAILED는 등록을 다시 시도하고, 만료로 거절되면 다시 재파싱한다).
	 *
	 * @return 기록했으면 true(점유를 잃었으면 false)
	 */
	boolean fail(RefreshTarget target, String errorCode, Instant now, Instant retryAt, int maxFailures) {
		return jdbc.update("""
			UPDATE company_documents
			SET index_refresh_failures = index_refresh_failures + 1, index_last_error = :code,
			    index_status = CASE WHEN index_refresh_failures + 1 < :max AND index_expires_at > :now THEN 'READY' ELSE 'FAILED' END,
			    index_next_retry_at = CASE WHEN index_refresh_failures + 1 < :max THEN CAST(:retryAt AS timestamptz) END,
			""" + CLEAR_REFRESH + " WHERE " + LEASED, lease(target).addValue("code", errorCode).addValue("now", ts(now))
			.addValue("retryAt", ts(retryAt)).addValue("max", maxFailures)) == 1;
	}

	/**
	 * 검색이 만료(410)를 알렸다: 후보 중 지금도 같은 색인(기업·내용 버전·색인 버전)이고 저장된 만료 시각이 지났거나 갱신 여유 안에
	 * 든 등록 완료 문서만 재파싱 시작을 지금으로 당긴다. 후보는 검색 허용 문서 전체라 만료가 먼 문서는 건드리지 않는다.
	 *
	 * @return 당긴 문서 수
	 */
	int pullForwardRefresh(UUID companyId, List<Candidate> candidates, Instant now, Instant refreshFrom, int maxFailures) {
		return pullForward(companyId, candidates, now, """
			AND index_status = 'READY' AND index_refresh_failures < :max
			AND (index_expires_at IS NULL OR index_expires_at <= :refreshFrom)
			AND (index_next_retry_at IS NULL OR index_next_retry_at > :now)
			""", new MapSqlParameterSource("refreshFrom", ts(refreshFrom)).addValue("max", maxFailures));
	}

	/**
	 * 검색이 색인 없음(409 AI_INDEX_NOT_READY)을 알렸다: 후보 중 지금도 같은 색인이고 아직 등록 전(대기·실패)인 문서의 다음 등록을
	 * 지금으로 당긴다. 실패 상한으로 멈춘 문서(다음 시도 없음)와 등록 중·완료·재파싱 중인 문서는 그대로 둔다.
	 *
	 * @return 당긴 문서 수
	 */
	int pullForwardRegistration(UUID companyId, List<Candidate> candidates, Instant now) {
		return pullForward(companyId, candidates, now, """
			AND index_status IN ('QUEUED', 'FAILED') AND index_next_retry_at > :now
			""", new MapSqlParameterSource());
	}

	// 후보마다 같은 색인인지 다시 보고(다른 기업·삭제·내용 버전·색인 버전이 다르면 그대로) 조건에 맞으면 다음 시각을 지금으로 당긴다.
	// 시각만 당기므로 같은 요청이 여러 번 와도 예약이 늘지 않는다
	private int pullForward(UUID companyId, List<Candidate> candidates, Instant now, String condition,
		MapSqlParameterSource params) {
		String sql = """
			UPDATE company_documents SET index_next_retry_at = :now
			WHERE id = :id AND company_id = :companyId AND document_status <> 'DELETED' AND content_version = :contentVersion
			  AND index_version IS NOT DISTINCT FROM :observedIndexVersion
			""" + condition;
		int[] updated = jdbc.batchUpdate(sql, candidates.stream().map(candidate -> new MapSqlParameterSource(params.getValues())
			.addValue("now", ts(now)).addValue("id", candidate.documentId()).addValue("companyId", companyId)
			.addValue("contentVersion", candidate.contentVersion())
			.addValue("observedIndexVersion", candidate.observedIndexVersion())).toArray(MapSqlParameterSource[]::new));
		return java.util.Arrays.stream(updated).sum();
	}

	/** 검색이 알린 확인 후보(문서·그때 본 내용 버전·색인 버전). */
	record Candidate(UUID documentId, long contentVersion, String observedIndexVersion) {
	}

	private static MapSqlParameterSource lease(RefreshTarget target) {
		return indexLease(target.documentId(), target.leaseUntil());
	}

	/**
	 * 점유한 색인 전용 재파싱.
	 *
	 * @param serviceJobId AI 요청 serviceJobId(075 index_refresh_service_job_id, 077 시도 ID가 아니다)
	 * @param attemptNo    AI attemptNo(문서별 번호 칸에서 받음)
	 * @param aiJobId      접수 전이면 null
	 * @param fileHash     파일 내용 해시(076 content_hash)
	 * @param leaseUntil   점유 만료 시각(결과를 쓸 때 점유 확인에 쓴다)
	 */
	record RefreshTarget(UUID documentId, UUID companyId, long contentVersion, UUID serviceJobId, int attemptNo,
						 String aiJobId, Instant startedAt, String storageUri, long byteSize, String fileFormat,
						 String fileHash, String originalName, Instant leaseUntil) {
	}
}
