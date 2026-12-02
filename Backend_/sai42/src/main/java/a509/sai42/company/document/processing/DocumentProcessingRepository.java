package a509.sai42.company.document.processing;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.common.entity.IdGenerator;

/**
	* 기업 문서 처리 시도(ERD 077)·값 후보(078)와 문서 처리·색인 상태(075 document_status·index_*). 시도 하나는 처리 작업 하나만 점유(lease_token)하고,
	* 점유한 작업만 쓴다(조건부 UPDATE). AI·GMS 호출은 트랜잭션 밖에서 하고 여기서는 짧게 쓴다.
	*/
@Repository
class DocumentProcessingRepository {

	private final NamedParameterJdbcTemplate jdbc;

	DocumentProcessingRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 업로드됐고 처리 기록이 없는 문서의 첫 시도를 만들고 문서를 처리 중으로 바꾼다. 같은 문서를 두 작업이 동시에 시작하지 않게
	 * 문서 행을 SKIP LOCKED로 잡는다(호출자 트랜잭션 안).
	 */
	void startUploaded(Instant now, int limit) {
		List<Started> documents = jdbc.query("""
			SELECT d.id, d.content_version, f.content_hash
			FROM company_documents d
			JOIN company_file_objects f ON f.id = d.company_file_object_id
			WHERE d.document_status = 'UPLOADED' AND f.storage_status = 'STORED'
			  AND NOT EXISTS (SELECT 1 FROM company_document_extraction_runs r WHERE r.company_document_id = d.id)
			ORDER BY d.uploaded_at, d.id
			LIMIT :limit
			FOR UPDATE OF d SKIP LOCKED
			""", new MapSqlParameterSource("limit", limit), (rs, rowNum) -> new Started(rs.getObject("id", UUID.class),
			rs.getLong("content_version"), rs.getString("content_hash")));
		for (Started document : documents) {
			insertRun(document.documentId(), 1, document.contentVersion(), document.fileHash(), now);
			markDocument(document.documentId(), "PROCESSING");
		}
	}

	/**
	 * 그 단계에서 할 일이 있는 시도를 점유한다(next_poll_at이 지났고 점유가 없거나 만료).
	 */
	List<ClaimedRun> claimDue(Stage stage, Instant now, Instant leaseUntil, int limit) {
		UUID token = UUID.randomUUID();
		return jdbc.query("""
			WITH due AS (
			    SELECT r.id FROM company_document_extraction_runs r
			    WHERE %s AND r.next_poll_at <= :now
			      AND (r.lease_expires_at IS NULL OR r.lease_expires_at < :now)
			    ORDER BY r.next_poll_at, r.id
			    LIMIT :limit
			    FOR UPDATE OF r SKIP LOCKED
			), claimed AS (
			    UPDATE company_document_extraction_runs r SET lease_token = :token, lease_expires_at = :leaseUntil
			    FROM due WHERE r.id = due.id
			    RETURNING r.id, r.company_document_id, r.ai_job_id, r.attempt_no, r.content_version, r.file_hash,
			              r.started_at, r.parse_result_id, r.parse_document_status, r.model_attempt_count,
			              r.model_request_sha256, r.model_response_json IS NOT NULL AS has_model_response, r.ai_attempt_no
			)
			SELECT c.*, d.company_id, d.document_type, d.original_name, f.storage_uri, f.byte_size, f.file_format,
			       (SELECT COALESCE(sum(x.model_attempt_count), 0) FROM company_document_extraction_runs x
			        JOIN company_documents xd ON xd.id = x.company_document_id
			        WHERE xd.company_id = d.company_id AND x.file_hash = c.file_hash
			          AND x.id <> c.id) AS prior_model_calls
			FROM claimed c
			JOIN company_documents d ON d.id = c.company_document_id
			JOIN company_file_objects f ON f.id = d.company_file_object_id
			""".formatted(stage.condition), new MapSqlParameterSource().addValue("now", ts(now))
			.addValue("leaseUntil", ts(leaseUntil)).addValue("token", token).addValue("limit", limit),
			(rs, rowNum) -> new ClaimedRun(rs.getObject("id", UUID.class), token,
				rs.getObject("company_document_id", UUID.class), rs.getObject("company_id", UUID.class),
				rs.getString("document_type"), rs.getString("ai_job_id"), rs.getInt("attempt_no"),
				rs.getLong("content_version"), rs.getString("file_hash"), rs.getString("original_name"),
				rs.getString("storage_uri"), rs.getLong("byte_size"), rs.getString("file_format"),
				rs.getTimestamp("started_at") == null ? null : rs.getTimestamp("started_at").toInstant(),
				rs.getString("parse_result_id"), rs.getString("parse_document_status"), rs.getInt("model_attempt_count"),
				rs.getInt("prior_model_calls"), rs.getString("model_request_sha256"),
				rs.getBoolean("has_model_response"), rs.getObject("ai_attempt_no", Integer.class)));
	}

	/**
	 * AI 접수 직전에 이 시도의 AI attemptNo를 발급한다. 075 문서별 번호(ai_attempt_seq)를 1 올려 받고 077 ai_attempt_no에 남긴다.
	 * 일반 처리와 색인 전용 재파싱이 같은 칸에서 받으므로 같은 문서 안에서 AI에 보내는 번호가 겹치거나 줄지 않는다(AI는 기존 최댓값보다
	 * 큰 번호만 새 작업으로 받는다). 잠금 순서는 문서(075) → 시도(077)로 문서 삭제와 같다. 호출자 트랜잭션 안에서 쓴다.
	 *
	 * @return 발급한 번호. 점유를 잃었거나 이미 번호가 있으면 null(호출자가 트랜잭션을 취소한다)
	 */
	Integer issueAiAttempt(ClaimedRun run) {
		Integer issued = jdbc.queryForObject("""
			UPDATE company_documents SET ai_attempt_seq = ai_attempt_seq + 1 WHERE id = :documentId RETURNING ai_attempt_seq
			""", new MapSqlParameterSource("documentId", run.documentId()), Integer.class);
		int recorded = jdbc.update("""
			UPDATE company_document_extraction_runs SET ai_attempt_no = :issued
			WHERE id = :id AND lease_token = :token AND ai_attempt_no IS NULL
			""", lease(run).addValue("issued", issued));
		return recorded == 1 ? issued : null;
	}

	/** 접수 완료: AI 작업 ID를 남기고 결과 확인을 예약한다. */
	boolean recordSubmitted(ClaimedRun run, String aiJobId, Instant now, Instant nextPoll) {
		return jdbc.update("""
			UPDATE company_document_extraction_runs
			SET ai_job_id = :aiJobId, run_status = 'PROCESSING', started_at = COALESCE(started_at, :now),
			    next_poll_at = :nextPoll, lease_token = NULL, lease_expires_at = NULL
			WHERE id = :id AND lease_token = :token
			""", lease(run).addValue("aiJobId", aiJobId).addValue("now", ts(now)).addValue("nextPoll", ts(nextPoll))) == 1;
	}

	/** GMS 예산 때문에 보내지 않았다: 대기 사유를 남기고 점유를 풀어 그 시각에 다시 본다(호출 수는 세지 않는다). */
	boolean waitForBudget(ClaimedRun run, String reason, Instant nextPoll) {
		return jdbc.update("""
			UPDATE company_document_extraction_runs
			SET wait_reason = :reason, next_poll_at = :nextPoll, lease_token = NULL, lease_expires_at = NULL
			WHERE id = :id AND lease_token = :token
			""", lease(run).addValue("reason", reason).addValue("nextPoll", ts(nextPoll))) == 1;
	}

	/** 아직 끝나지 않았거나 잠시 실패했다: 점유를 풀고 다음에 다시 한다. */
	boolean reschedule(ClaimedRun run, Instant nextPoll) {
		return jdbc.update("""
			UPDATE company_document_extraction_runs
			SET next_poll_at = :nextPoll, lease_token = NULL, lease_expires_at = NULL
			WHERE id = :id AND lease_token = :token
			""", lease(run).addValue("nextPoll", ts(nextPoll))) == 1;
	}

	/**
	 * 파싱 결과 저장. 이 시도가 문서의 최신 시도이고 문서 내용 버전·파일 해시가 그대로이며 삭제되지 않았을 때만 쓴다(ERD 077).
	 * 다음 단계(값 후보 추출)가 바로 가져가도록 next_poll_at을 지금으로 둔다.
	 *
	 * @return 썼으면 true. 오래된 시도이거나 점유를 잃었으면 false
	 */
	boolean storeParseResult(ClaimedRun run, String parseResultId, String resultSha256, String documentStatus,
		String resultJson, Instant now) {
		return jdbc.update("""
			UPDATE company_document_extraction_runs r
			SET parse_result_id = :parseResultId, parse_result_sha256 = :sha, parse_document_status = :documentStatus,
			    parse_result_json = CAST(:json AS jsonb), next_poll_at = :now, lease_token = NULL, lease_expires_at = NULL
			FROM company_documents d
			JOIN company_file_objects f ON f.id = d.company_file_object_id
			WHERE r.id = :id AND r.lease_token = :token AND d.id = r.company_document_id
			  AND d.document_status <> 'DELETED' AND d.content_version = r.content_version AND f.content_hash = r.file_hash
			  AND r.attempt_no = (SELECT max(x.attempt_no) FROM company_document_extraction_runs x
			                      WHERE x.company_document_id = r.company_document_id)
			""", lease(run).addValue("parseResultId", parseResultId).addValue("sha", resultSha256)
			.addValue("documentStatus", documentStatus).addValue("json", resultJson).addValue("now", ts(now))) == 1;
	}

	/** 추출 입력: 저장한 파싱 결과 봉투의 parsedDocument(문서 본문이 들어 있어 필요할 때만 읽는다). */
	String parsedDocument(UUID runId) {
		return jdbc.queryForObject("""
			SELECT parse_result_json->'parsedDocument' FROM company_document_extraction_runs WHERE id = :id
			""", new MapSqlParameterSource("id", runId), String.class);
	}

	/** 보관한 GMS 원응답(postprocess만 다시 할 때). */
	String modelResponse(UUID runId) {
		return jdbc.queryForObject("SELECT model_response_json FROM company_document_extraction_runs WHERE id = :id",
			new MapSqlParameterSource("id", runId), String.class);
	}

	/**
	 * GMS 호출 전에 호출 1번을 먼저 센다(호출 뒤 프로세스가 죽거나 기록이 실패해도 횟수가 빠지지 않게). 점유 중이고, 이 시도의 수가
	 * 읽은 값 그대로이며, 같은 기업의 같은 파일(내용 해시) 합계가 한도 미만일 때만 늘린다. 문서를 지우고 같은 파일을 다시 올려도
	 * 새로 세지 않는다. 점유는 유지한다.
	 *
	 * @return 셌으면 true. 점유를 잃었거나 한도에 닿았으면 false(호출하지 않는다)
	 */
	boolean reserveModelCall(ClaimedRun run, int maxCalls) {
		return jdbc.update("""
			UPDATE company_document_extraction_runs r
			SET model_attempt_count = r.model_attempt_count + 1, wait_reason = NULL
			WHERE r.id = :id AND r.lease_token = :token AND r.model_attempt_count = :count
			  AND (SELECT COALESCE(sum(x.model_attempt_count), 0) FROM company_document_extraction_runs x
			       JOIN company_documents xd ON xd.id = x.company_document_id
			       JOIN company_documents rd ON rd.id = r.company_document_id
			       WHERE xd.company_id = rd.company_id AND x.file_hash = r.file_hash) < :max
			""", lease(run).addValue("count", run.modelAttemptCount()).addValue("max", maxCalls)) == 1;
	}

	/**
	 * GMS 응답을 받았다: 요청 해시·원응답·호출 ID를 남긴다(postprocess나 정산이 실패해도 다시 부르지 않게). 점유는 유지한다.
	 */
	boolean recordModelResponse(ClaimedRun run, String requestSha256, String responseJson, UUID callId) {
		return jdbc.update("""
			UPDATE company_document_extraction_runs
			SET model_request_sha256 = :sha, model_response_json = CAST(:response AS jsonb), model_call_id = :callId
			WHERE id = :id AND lease_token = :token
			""", lease(run).addValue("sha", requestSha256).addValue("response", responseJson)
			.addValue("callId", callId)) == 1;
	}

	/** 보관한 GMS 원응답의 호출 ID(정산을 이어서 할 때). */
	UUID modelCallId(UUID runId) {
		return jdbc.queryForObject("SELECT model_call_id FROM company_document_extraction_runs WHERE id = :id",
			new MapSqlParameterSource("id", runId), UUID.class);
	}

	/**
	 * 값 후보 추출 완료: 078에 후보를 넣고 시도를 성공으로 닫는다. 문서는 처리 완료.
	 */
	boolean completeExtraction(ClaimedRun run, Extracted extracted, List<CandidateValue> values, Instant now) {
		int updated = jdbc.update("""
			UPDATE company_document_extraction_runs
			SET run_status = 'SUCCEEDED', completed_at = :now, extraction_status = :status,
			    extraction_result_sha256 = :sha, item_count = :itemCount, model_version = :model,
			    prompt_version = :prompt, next_poll_at = NULL, lease_token = NULL, lease_expires_at = NULL
			WHERE id = :id AND lease_token = :token
			""", lease(run).addValue("now", ts(now)).addValue("status", extracted.status())
			.addValue("sha", extracted.resultSha256()).addValue("itemCount", extracted.itemCount())
			.addValue("model", extracted.modelVersion()).addValue("prompt", extracted.promptVersion()));
		if (updated == 0) {
			return false;
		}
		jdbc.batchUpdate("""
			INSERT INTO company_document_extracted_values (id, company_document_extraction_run_id, field_code, item_order,
			    proposed_value_json, raw_text, location_json, proposal_status, candidate_id)
			VALUES (:id, :runId, :fieldCode, :itemOrder, CAST(:value AS jsonb), :rawText, CAST(:location AS jsonb),
			        :proposalStatus, :candidateId)
			""", values.stream().map(value -> new MapSqlParameterSource().addValue("id", IdGenerator.newId())
			.addValue("runId", run.runId()).addValue("fieldCode", value.fieldCode()).addValue("itemOrder", value.itemOrder())
			.addValue("value", value.proposedValueJson()).addValue("rawText", value.rawText())
			.addValue("location", value.locationJson()).addValue("proposalStatus", value.proposalStatus())
			.addValue("candidateId", value.candidateId())).toArray(MapSqlParameterSource[]::new));
		markDocument(run.documentId(), "PROCESSED");
		return true;
	}

	/**
	 * 시도를 닫는다(실패·취소). extractionStatus는 추출 단계에서 닫을 때만 넣는다.
	 *
	 * @return 닫았으면 true(점유를 잃었으면 false)
	 */
	boolean close(ClaimedRun run, String runStatus, String errorCode, String extractionStatus, Instant now) {
		return jdbc.update("""
			UPDATE company_document_extraction_runs
			SET run_status = :status, completed_at = :now, error_code = :code,
			    extraction_status = COALESCE(:extractionStatus, extraction_status),
			    next_poll_at = NULL, lease_token = NULL, lease_expires_at = NULL
			WHERE id = :id AND lease_token = :token
			""", lease(run).addValue("status", runStatus).addValue("now", ts(now)).addValue("code", errorCode)
			.addValue("extractionStatus", extractionStatus)) == 1;
	}

	/** 새 시도(attempt_no + 1)를 retryAt에 예약한다(처음부터 다시 파싱). */
	void retry(ClaimedRun run, Instant retryAt) {
		insertRun(run.documentId(), run.attemptNo() + 1, run.contentVersion(), run.fileHash(), retryAt);
	}

	/**
	 * 다시 처리할 문서를 잠그고 최신 시도와 함께 읽는다(같은 문서 다시 처리가 겹치지 않게).
	 */
	Optional<ReprocessTarget> lockForReprocess(UUID companyId, UUID documentId) {
		return jdbc.query("""
			SELECT d.document_status, d.content_version, f.content_hash,
			       r.run_status, r.attempt_no, r.error_code, r.content_version AS run_content_version, r.file_hash AS run_file_hash
			FROM company_documents d
			JOIN company_file_objects f ON f.id = d.company_file_object_id
			LEFT JOIN LATERAL (
			    SELECT x.run_status, x.attempt_no, x.error_code, x.content_version, x.file_hash FROM company_document_extraction_runs x
			    WHERE x.company_document_id = d.id ORDER BY x.attempt_no DESC LIMIT 1
			) r ON TRUE
			WHERE d.id = :id AND d.company_id = :companyId AND d.document_status <> 'DELETED'
			FOR UPDATE OF d
			""", new MapSqlParameterSource("id", documentId).addValue("companyId", companyId),
			(rs, rowNum) -> new ReprocessTarget(documentId,
				rs.getString("document_status"), rs.getLong("content_version"), rs.getString("content_hash"),
				rs.getString("run_status"), rs.getInt("attempt_no"), rs.getString("error_code"),
				rs.getLong("run_content_version") == rs.getLong("content_version")
					&& java.util.Objects.equals(rs.getString("run_file_hash"), rs.getString("content_hash")))).stream().findFirst();
	}

	/** 다시 처리: 새 시도를 지금 예약하고 문서를 처리 중으로 되돌린다. */
	void requeue(ReprocessTarget target, Instant now) {
		insertRun(target.documentId(), target.latestAttemptNo() + 1, target.contentVersion(), target.fileHash(), now);
		jdbc.update("""
			UPDATE company_documents SET document_status = 'PROCESSING'
			WHERE id = :id AND document_status IN ('PROCESSED', 'PROCESSING_FAILED')
			""", new MapSqlParameterSource("id", target.documentId()));
	}

	/** 처리 중인 문서의 처리 상태를 바꾼다(PROCESSED·PROCESSING_FAILED). */
	void markDocument(UUID documentId, String documentStatus) {
		jdbc.update("""
			UPDATE company_documents SET document_status = :status
			WHERE id = :id AND document_status IN ('UPLOADED', 'PROCESSING')
			""", new MapSqlParameterSource("id", documentId).addValue("status", documentStatus));
	}

	/**
	 * 파싱 결과를 새로 저장한 문서를 색인 대기로 두고 그 파싱 작업을 색인 대상으로 남긴다(새 결과로 다시 등록). 색인이 꺼져 있어도
	 * 표시해 두고, 켜면 이어서 등록한다. AI 번호가 지금 색인 대상보다 클 때만 바꾼다(옛 결과가 새 결과를 덮지 않게). 진행 중이던
	 * 색인 전용 재파싱은 새 결과가 대신하므로 버리고, 재파싱 실패 수는 0으로 되돌린다. 삭제 중·삭제된 색인은 건드리지 않는다.
	 *
	 * @param aiJobId     파싱 결과의 AI 작업 ID
	 * @param aiAttemptNo 그 작업을 접수한 AI attemptNo
	 */
	void queueIndex(UUID documentId, String aiJobId, int aiAttemptNo, Instant now) {
		jdbc.update("""
			UPDATE company_documents
			SET index_status = 'QUEUED', index_next_retry_at = :now, index_last_error = NULL,
			    index_source_ai_job_id = :aiJobId, index_source_attempt_no = :aiAttemptNo, index_refresh_failures = 0,
			""" + DocumentIndexRefreshRepository.CLEAR_REFRESH + """

			WHERE id = :id AND index_status NOT IN ('DELETE_PENDING', 'DELETED')
			  AND (index_source_attempt_no IS NULL OR index_source_attempt_no < :aiAttemptNo)
			""", new MapSqlParameterSource("id", documentId).addValue("now", ts(now)).addValue("aiJobId", aiJobId)
			.addValue("aiAttemptNo", aiAttemptNo));
	}

	/**
	 * 색인 등록할 문서를 점유한다: 대기 중이거나, 실패 뒤 다시 할 때가 됐거나, 진행 중인데 점유가 만료된 문서. 진행 중인 동안
	 * index_next_retry_at은 점유 만료 시각이고, 결과는 그 값이 그대로일 때만 쓴다(그사이 다시 대기가 됐으면 버림).
	 */
	List<IndexTarget> claimIndexDue(Instant now, Instant leaseUntil, int limit) {
		return jdbc.query("""
			WITH due AS (
			    SELECT d.id FROM company_documents d
			    WHERE d.index_status IN ('QUEUED', 'FAILED', 'PROCESSING') AND d.index_next_retry_at <= :now
			      AND d.document_status <> 'DELETED'
			    ORDER BY d.index_next_retry_at, d.id
			    LIMIT :limit
			    FOR UPDATE OF d SKIP LOCKED
			), claimed AS (
			    UPDATE company_documents d SET index_status = 'PROCESSING', index_next_retry_at = :leaseUntil
			    FROM due WHERE d.id = due.id
			    RETURNING d.id, d.company_id, d.content_version, d.index_source_ai_job_id
			)
			SELECT * FROM claimed
			""", new MapSqlParameterSource("now", ts(now)).addValue("leaseUntil", ts(leaseUntil)).addValue("limit", limit),
			(rs, rowNum) -> new IndexTarget(rs.getObject("id", UUID.class), rs.getObject("company_id", UUID.class),
				rs.getLong("content_version"), rs.getString("index_source_ai_job_id"), leaseUntil));
	}

	/** 색인 등록 완료: 색인 버전과 만료 시각(이 시각 전에 색인 전용 재파싱으로 갱신한다)을 남기고 재파싱 실패 수를 지운다. */
	boolean completeIndex(IndexTarget target, String indexVersion, Instant expiresAt) {
		return jdbc.update("""
			UPDATE company_documents
			SET index_status = 'READY', index_version = :version, index_expires_at = :expiresAt, index_next_retry_at = NULL,
			    index_last_error = NULL, index_refresh_failures = 0
			WHERE id = :id AND index_status = 'PROCESSING' AND index_next_retry_at = :leaseUntil
			""", indexLease(target).addValue("version", indexVersion).addValue("expiresAt", ts(expiresAt))) == 1;
	}

	/** 색인 등록 실패: 오류 코드를 남기고 retryAt에 다시 한다(null이면 더 하지 않는다). */
	boolean failIndex(IndexTarget target, String errorCode, Instant retryAt) {
		return jdbc.update("""
			UPDATE company_documents
			SET index_status = 'FAILED', index_last_error = :code, index_next_retry_at = :retryAt
			WHERE id = :id AND index_status = 'PROCESSING' AND index_next_retry_at = :leaseUntil
			""", indexLease(target).addValue("code", errorCode).addValue("retryAt", ts(retryAt))) == 1;
	}

	/**
	 * AI 색인에서 지울 문서(문서 삭제 뒤 DELETE_PENDING)를 점유한다. 상태는 DELETE_PENDING 그대로 두고(등록 점유 PROCESSING과
	 * 섞지 않음) index_next_retry_at을 점유 만료 시각으로 바꾼다. 결과는 그 값이 그대로일 때만 쓴다.
	 */
	List<IndexDeletion> claimIndexDeletes(Instant now, Instant leaseUntil, int limit) {
		return jdbc.query("""
			WITH due AS (
			    SELECT d.id FROM company_documents d
			    WHERE d.index_status = 'DELETE_PENDING' AND d.index_next_retry_at <= :now
			    ORDER BY d.index_next_retry_at, d.id
			    LIMIT :limit
			    FOR UPDATE OF d SKIP LOCKED
			)
			UPDATE company_documents d SET index_next_retry_at = :leaseUntil
			FROM due WHERE d.id = due.id
			RETURNING d.id
			""", new MapSqlParameterSource("now", ts(now)).addValue("leaseUntil", ts(leaseUntil)).addValue("limit", limit),
			(rs, rowNum) -> new IndexDeletion(rs.getObject("id", UUID.class), leaseUntil));
	}

	/** 색인 제거 완료. */
	boolean completeIndexDelete(IndexDeletion target) {
		return jdbc.update("""
			UPDATE company_documents SET index_status = 'DELETED', index_next_retry_at = NULL, index_last_error = NULL
			WHERE id = :id AND index_status = 'DELETE_PENDING' AND index_next_retry_at = :leaseUntil
			""", indexLease(target.documentId(), target.leaseUntil())) == 1;
	}

	/** 색인 제거 실패: 오류 코드를 남기고 retryAt에 다시 한다(삭제 대기 유지). */
	boolean failIndexDelete(IndexDeletion target, String errorCode, Instant retryAt) {
		return jdbc.update("""
			UPDATE company_documents SET index_last_error = :code, index_next_retry_at = :retryAt
			WHERE id = :id AND index_status = 'DELETE_PENDING' AND index_next_retry_at = :leaseUntil
			""", indexLease(target.documentId(), target.leaseUntil()).addValue("code", errorCode)
			.addValue("retryAt", ts(retryAt))) == 1;
	}

	static MapSqlParameterSource indexLease(IndexTarget target) {
		return indexLease(target.documentId(), target.leaseUntil());
	}

	static MapSqlParameterSource indexLease(UUID documentId, Instant leaseUntil) {
		return new MapSqlParameterSource("id", documentId).addValue("leaseUntil", ts(leaseUntil));
	}

	// 추출 버전은 시도 번호와 같게 둔다(문서마다 둘 다 유일)
	private void insertRun(UUID documentId, int attemptNo, long contentVersion, String fileHash, Instant nextPoll) {
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no,
			    content_version, file_hash, extraction_version, next_poll_at)
			VALUES (:id, :documentId, 'QUEUED', :attemptNo, :contentVersion, :fileHash, :attemptNo, :nextPoll)
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("documentId", documentId)
			.addValue("attemptNo", attemptNo).addValue("contentVersion", contentVersion).addValue("fileHash", fileHash)
			.addValue("nextPoll", ts(nextPoll)));
	}

	private static MapSqlParameterSource lease(ClaimedRun run) {
		return new MapSqlParameterSource("id", run.runId()).addValue("token", run.leaseToken());
	}

	static Timestamp ts(Instant instant) {
		return instant == null ? null : Timestamp.from(instant);
	}

	/**
	 * 처리 단계. 파싱: 파싱 결과가 아직 없는 대기·진행 중. 추출: 파싱 결과가 있고 추출 결과가 아직 없는 진행 중.
	 * 조건은 상수 SQL이라 claimDue에 그대로 끼워 넣는다(사용자 입력 없음).
	 */
	enum Stage {
		PARSE("r.run_status IN ('QUEUED', 'PROCESSING') AND r.parse_result_id IS NULL"),
		EXTRACT("r.run_status = 'PROCESSING' AND r.parse_result_id IS NOT NULL AND r.extraction_status IS NULL");

		private final String condition;

		Stage(String condition) {
			this.condition = condition;
		}
	}

	private record Started(UUID documentId, long contentVersion, String fileHash) {
	}

	/**
	 * @param latestRunStatus 최신 시도 상태. 시도가 없으면 null
	 * @param latestAttemptNo 최신 시도 번호. 시도가 없으면 0
	 */
	record ReprocessTarget(UUID documentId, String documentStatus, long contentVersion,
						   String fileHash, String latestRunStatus, int latestAttemptNo, String latestErrorCode, boolean latestContentMatches) {
	}

	/**
	 * 점유한 시도와 처리에 필요한 문서 정보.
	 *
	 * @param runId            077 id = serviceJobId(extractionId)
	 * @param aiJobId          접수 전이면 null
	 * @param startedAt        처음 접수한 시각. 접수 전이면 null
	 * @param modelAttemptCount 이 시도의 GMS 호출 수
	 * @param priorModelCalls  같은 문서·내용 버전의 다른 시도들이 쓴 GMS 호출 수
	 * @param hasModelResponse GMS 원응답을 이미 보관했는지(그러면 다시 부르지 않는다)
	 * @param aiAttemptNo      AI에 보낸(보낼) attemptNo. 접수 직전에 발급하므로 그 전이면 null. attemptNo(재시도 횟수)와 다를 수 있다
	 */
	record ClaimedRun(UUID runId, UUID leaseToken, UUID documentId, UUID companyId, String documentType,
					  String aiJobId, int attemptNo, long contentVersion, String fileHash, String originalName,
					  String storageUri, long byteSize, String fileFormat, Instant startedAt, String parseResultId,
					  String parseDocumentStatus, int modelAttemptCount, int priorModelCalls,
					  String modelRequestSha256, boolean hasModelResponse, Integer aiAttemptNo) {

		/**
		 * AI 응답 대조에 쓸 attemptNo. 번호 칸이 생기기 전(V202611120900_01 이전) 앱이 접수한 시도는 비어 있어 attemptNo를 그대로
		 * 보냈던 값으로 쓴다.
		 */
		int sentAttemptNo() {
			return aiAttemptNo != null ? aiAttemptNo : attemptNo;
		}

		/** 같은 기업의 같은 파일(내용 해시)에서 지금까지 쓴 GMS 호출 수(이전 시도·다시 올린 문서 + 이 시도). */
		int modelCallsUsed() {
			return priorModelCalls + modelAttemptCount;
		}
	}

	/**
	 * 색인 등록 대상 문서.
	 *
	 * @param aiJobId    색인 대상 파싱 작업(075 index_source_ai_job_id). 없으면 null
	 * @param leaseUntil 점유 만료 시각(결과를 쓸 때 점유 확인에 쓴다)
	 */
	record IndexTarget(UUID documentId, UUID companyId, long contentVersion, String aiJobId, Instant leaseUntil) {
	}

	/**
	 * 색인에서 지울 문서.
	 *
	 * @param leaseUntil 점유 만료 시각(결과를 쓸 때 점유 확인에 쓴다)
	 */
	record IndexDeletion(UUID documentId, Instant leaseUntil) {
	}

	/**
	 * @param status    AI overallStatus(COMPLETE·PARTIAL·FAILED·NOT_EXECUTED)
	 * @param itemCount 후보 수(정상 0건이면 0)
	 */
	record Extracted(String status, String resultSha256, int itemCount, String modelVersion, String promptVersion) {
	}

	/**
	 * 078 한 행(필드 후보 하나).
	 *
	 * @param fieldCode   종류.필드(예: PROJECT.totalAmount)
	 * @param candidateId 필드 후보 ID(candidateId.field). 시도 안에서 유일
	 */
	record CandidateValue(String fieldCode, int itemOrder, String proposedValueJson, String rawText,
						  String locationJson, String proposalStatus, String candidateId) {
	}
}
