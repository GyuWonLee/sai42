package a509.sai42.notice.quality;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;

/**
 * 015 문서 PROCESSING 행(run_type {@code DOCUMENT_PIPELINE}) 기록(ERD 015·5.2.3, BE3 1차 범위 2026-11-03).
 *
 * <ul>
 *   <li>시작: 006 문서 행 {@code FOR UPDATE} 아래 그 문서의 PROCESSING 시도 MAX+1을 {@code attempt_no}로 발급(문서 전체 단조 증가,
 *       run_type별 초기화 없음). 행 id가 AI 파싱 요청의 {@code serviceJobId}다. {@code content_version}·{@code file_hash} 필수(DB CHECK).</li>
 *   <li>진행·종료: 상태 전이 조건(QUEUED → PROCESSING → SUCCEEDED/FAILED/CANCELLED)을 WHERE로 붙여 늦은 갱신을 거절한다.
 *       종료 상태에서 {@code completed_at}을 채우고 polling·점유 칸을 비운다.</li>
 *   <li>하지 않는 것: AI 호출·polling 자체, 결과 적재, 006 {@code extraction_status} 갱신(채택 경로 별도), 공고 수준 PROCESSING
 *       (run_type 미등록).</li>
 * </ul>
 *
 * <p>호출처: {@code NoticeDocumentParseRunner}(2026-11-04, 스프링 빈 미등록·운영 비활성). 폴링 대상 점유·재예약은
 * {@link #claimDuePolls}·{@link #reschedulePoll}.</p>
 */
@Service
public class DocumentProcessingRunRecorder {

	public static final String RUN_TYPE_DOCUMENT_PIPELINE = "DOCUMENT_PIPELINE";

	private final NamedParameterJdbcTemplate jdbc;

	public DocumentProcessingRunRecorder(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 새 시도를 QUEUED로 만든다.
	 *
	 * @return 015 행 id(= serviceJobId)와 발급한 attempt_no
	 */
	@Transactional
	public Started start(UUID revisionId, UUID documentId, long contentVersion, String fileHash,
		String policyVersion, Instant requestedAt) {
		Objects.requireNonNull(revisionId, "revisionId");
		Objects.requireNonNull(documentId, "documentId");
		requireText(fileHash, "fileHash");
		requireText(policyVersion, "policyVersion");
		if (contentVersion <= 0) {
			throw new IllegalArgumentException("contentVersion은 1 이상이어야 합니다.");
		}
		List<UUID> locked = jdbc.queryForList("""
			SELECT id FROM document WHERE id = :documentId AND opportunity_revision_id = :revisionId FOR UPDATE
			""", new MapSqlParameterSource().addValue("documentId", documentId).addValue("revisionId", revisionId),
			UUID.class);
		if (locked.isEmpty()) {
			throw new IllegalArgumentException("공고 버전 소속 문서가 아닙니다: " + documentId);
		}
		int attemptNo = jdbc.queryForObject("""
			SELECT COALESCE(MAX(attempt_no), 0) + 1 FROM processing_run
			WHERE document_id = :documentId AND event_type = 'PROCESSING'
			""", new MapSqlParameterSource("documentId", documentId), Integer.class);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO processing_run (id, opportunity_revision_id, document_id, event_type, run_type, run_status,
			    policy_version, attempt_no, content_version, file_hash, created_at)
			VALUES (:id, :revisionId, :documentId, 'PROCESSING', :runType, 'QUEUED', :policy, :attemptNo,
			        :contentVersion, :fileHash, :createdAt)
			""", new MapSqlParameterSource().addValue("id", id).addValue("revisionId", revisionId)
			.addValue("documentId", documentId).addValue("runType", RUN_TYPE_DOCUMENT_PIPELINE)
			.addValue("policy", policyVersion).addValue("attemptNo", attemptNo).addValue("contentVersion", contentVersion)
			.addValue("fileHash", fileHash).addValue("createdAt", Timestamp.from(requestedAt)));
		return new Started(id, attemptNo);
	}

	/** QUEUED → PROCESSING(AI 작업 접수). 다른 상태면 false. */
	@Transactional
	public boolean markProcessing(UUID runId, String aiJobId, Instant startedAt, Instant nextPollAt) {
		return jdbc.update("""
			UPDATE processing_run
			SET run_status = 'PROCESSING', ai_job_id = :aiJobId, started_at = :startedAt, next_poll_at = :nextPollAt
			WHERE id = :id AND event_type = 'PROCESSING' AND run_status = 'QUEUED'
			""", new MapSqlParameterSource().addValue("id", runId).addValue("aiJobId", aiJobId)
			.addValue("startedAt", Timestamp.from(startedAt))
			.addValue("nextPollAt", nextPollAt == null ? null : Timestamp.from(nextPollAt))) == 1;
	}

	/** 종료(SUCCEEDED·FAILED·CANCELLED). 이미 종료됐으면 false. */
	@Transactional
	public boolean finish(UUID runId, Terminal status, Instant completedAt, String errorCode, String errorMessage) {
		Objects.requireNonNull(status, "status");
		return jdbc.update("""
			UPDATE processing_run
			SET run_status = :status, completed_at = :completedAt, error_code = :errorCode, error_message = :errorMessage,
			    next_poll_at = NULL, lease_token = NULL, lease_expires_at = NULL,
			    started_at = COALESCE(started_at, :completedAt)
			WHERE id = :id AND event_type = 'PROCESSING' AND run_status IN ('QUEUED', 'PROCESSING')
			""", new MapSqlParameterSource().addValue("id", runId).addValue("status", status.name())
			.addValue("completedAt", Timestamp.from(completedAt)).addValue("errorCode", errorCode)
			.addValue("errorMessage", errorMessage)) == 1;
	}

	/**
	 * 조회 시각이 된 PROCESSING 행을 점유한다(015 {@code next_poll_at}·{@code lease_token}·{@code lease_expires_at}).
	 * 점유가 없거나 만료된 행만 고르고, 여러 실행기가 같은 행을 받지 않도록 {@code FOR UPDATE SKIP LOCKED}를 쓴다.
	 * 한 번에 점유한 행은 같은 점유 토큰을 받는다.
	 */
	@Transactional
	public List<ClaimedPoll> claimDuePolls(Instant now, Duration leaseFor, int limit) {
		return claimDuePolls(now, leaseFor, limit, null);
	}

	@Transactional
	public List<ClaimedPoll> claimDuePolls(Instant now, Duration leaseFor, int limit, UUID revisionId) {
		Objects.requireNonNull(now, "now");
		Objects.requireNonNull(leaseFor, "leaseFor");
		if (leaseFor.isNegative() || leaseFor.isZero() || limit <= 0) {
			throw new IllegalArgumentException("leaseFor·limit은 양수여야 합니다.");
		}
		return jdbc.query("""
			UPDATE processing_run p
			SET lease_token = :leaseToken, lease_expires_at = :leaseUntil
			WHERE p.id IN (
			    SELECT id FROM processing_run
			    WHERE event_type = 'PROCESSING' AND run_status = 'PROCESSING' AND document_id IS NOT NULL
			      AND ai_job_id IS NOT NULL AND next_poll_at <= :now
			      AND (CAST(:revisionId AS uuid) IS NULL OR opportunity_revision_id = :revisionId)
			      AND (lease_expires_at IS NULL OR lease_expires_at <= :now)
			    ORDER BY next_poll_at, id
			    LIMIT :limit
			    FOR UPDATE SKIP LOCKED)
			RETURNING p.id, p.opportunity_revision_id, p.document_id, p.ai_job_id, p.attempt_no, p.content_version,
			          p.file_hash, p.lease_token
			""", new MapSqlParameterSource().addValue("now", Timestamp.from(now))
			.addValue("leaseToken", IdGenerator.newId())
			.addValue("leaseUntil", Timestamp.from(now.plus(leaseFor))).addValue("limit", limit)
			.addValue("revisionId", revisionId),
			(rs, n) -> new ClaimedPoll(rs.getObject("id", UUID.class), rs.getObject("opportunity_revision_id", UUID.class),
				rs.getObject("document_id", UUID.class), rs.getString("ai_job_id"), rs.getInt("attempt_no"),
							rs.getLong("content_version"), rs.getString("file_hash"), rs.getObject("lease_token", UUID.class)));
	}

	/** 아직 끝나지 않은 행의 다음 조회 시각을 정하고 점유를 푼다. 점유 토큰이 다르거나 이미 종료됐으면 false. */
	@Transactional
	public boolean reschedulePoll(UUID runId, UUID leaseToken, Instant nextPollAt) {
		Objects.requireNonNull(leaseToken, "leaseToken");
		Objects.requireNonNull(nextPollAt, "nextPollAt");
		return jdbc.update("""
			UPDATE processing_run
			SET next_poll_at = :nextPollAt, lease_token = NULL, lease_expires_at = NULL
			WHERE id = :id AND event_type = 'PROCESSING' AND run_status = 'PROCESSING' AND lease_token = :leaseToken
			""", new MapSqlParameterSource().addValue("id", runId).addValue("leaseToken", leaseToken)
			.addValue("nextPollAt", Timestamp.from(nextPollAt))) == 1;
	}

	/**
	 * {@code createdBefore} 이전에 만들어져 아직 QUEUED이고 AI 작업 id가 없는 시도(접수 응답 미확인)를 최대 {@code limit}건 FAILED로
	 * 닫는다. 폴링 대상이 아니라 닫지 않으면 그 문서의 새 접수를 계속 막는다({@link #hasOpenAttempt}).
	 * {@code FOR UPDATE SKIP LOCKED}라 같은 행을 두 실행기가 함께 닫지 않는다.
	 *
	 * @return 닫은 015 행 id
	 */
	@Transactional
	public List<UUID> failUnconfirmedSubmissions(Instant createdBefore, Instant completedAt, String errorCode,
		String errorMessage, int limit) {
		return failUnconfirmedSubmissions(createdBefore, completedAt, errorCode, errorMessage, limit, null);
	}

	@Transactional
	public List<UUID> failUnconfirmedSubmissions(Instant createdBefore, Instant completedAt, String errorCode,
		String errorMessage, int limit, UUID revisionId) {
		Objects.requireNonNull(createdBefore, "createdBefore");
		Objects.requireNonNull(completedAt, "completedAt");
		requireText(errorCode, "errorCode");
		if (limit <= 0) {
			throw new IllegalArgumentException("limit은 양수여야 합니다.");
		}
		return jdbc.queryForList("""
			UPDATE processing_run p
			SET run_status = 'FAILED', completed_at = :completedAt, error_code = :errorCode, error_message = :errorMessage,
			    started_at = COALESCE(started_at, :completedAt),
			    next_poll_at = NULL, lease_token = NULL, lease_expires_at = NULL
			WHERE p.id IN (
			    SELECT id FROM processing_run
			    WHERE event_type = 'PROCESSING' AND run_status = 'QUEUED' AND ai_job_id IS NULL
			      AND created_at <= :createdBefore
			      AND (CAST(:revisionId AS uuid) IS NULL OR opportunity_revision_id = :revisionId)
			    ORDER BY created_at, id
			    LIMIT :limit
			    FOR UPDATE SKIP LOCKED)
			RETURNING p.id
			""", new MapSqlParameterSource().addValue("createdBefore", Timestamp.from(createdBefore))
			.addValue("completedAt", Timestamp.from(completedAt)).addValue("errorCode", errorCode)
			.addValue("errorMessage", errorMessage).addValue("limit", limit).addValue("revisionId", revisionId), UUID.class);
	}

	/** 같은 문서의 아직 끝나지 않은(QUEUED·PROCESSING) 시도. 여러 건이면 가장 최근 시도. */
	@Transactional(readOnly = true)
	public Optional<OpenAttempt> findOpenAttempt(UUID documentId) {
		return jdbc.query("""
			SELECT id, opportunity_revision_id, run_status, ai_job_id, attempt_no, content_version, file_hash, created_at
			FROM processing_run
			WHERE document_id = :documentId AND event_type = 'PROCESSING' AND run_status IN ('QUEUED', 'PROCESSING')
			ORDER BY attempt_no DESC
			LIMIT 1
			""", new MapSqlParameterSource("documentId", documentId),
			(rs, n) -> new OpenAttempt(rs.getObject("id", UUID.class), rs.getObject("opportunity_revision_id", UUID.class),
				rs.getString("run_status"), rs.getString("ai_job_id"), rs.getInt("attempt_no"), rs.getLong("content_version"),
				rs.getString("file_hash"), rs.getTimestamp("created_at").toInstant())).stream().findFirst();
	}

	/** 같은 문서에 아직 끝나지 않은(QUEUED·PROCESSING) 시도가 있는지. */
	@Transactional(readOnly = true)
	public boolean hasOpenAttempt(UUID documentId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM processing_run WHERE document_id = :documentId AND event_type = 'PROCESSING'
			               AND run_status IN ('QUEUED', 'PROCESSING'))
			""", new MapSqlParameterSource("documentId", documentId), Boolean.class));
	}

	private static void requireText(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(name + "은(는) 비어 있을 수 없습니다.");
		}
	}

	public record Started(UUID runId, int attemptNo) {
	}

	/** 끝나지 않은 시도. {@code aiJobId}가 없으면 접수 응답을 아직 확인하지 못한 QUEUED다. */
	public record OpenAttempt(UUID runId, UUID revisionId, String runStatus, String aiJobId, int attemptNo,
							  long contentVersion, String fileHash, Instant createdAt) {

		public boolean unconfirmed() {
			return "QUEUED".equals(runStatus) && aiJobId == null;
		}
	}

	/** 점유한 폴링 대상. {@code runId}가 serviceJobId, {@code revisionId}가 noticeVersionId다. */
	public record ClaimedPoll(UUID runId, UUID revisionId, UUID documentId, String aiJobId, int attemptNo,
							  long contentVersion, String fileHash, UUID leaseToken) {
	}

	public enum Terminal {
		SUCCEEDED, FAILED, CANCELLED
	}
}
