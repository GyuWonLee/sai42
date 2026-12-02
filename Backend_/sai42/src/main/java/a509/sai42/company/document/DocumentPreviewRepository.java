package a509.sai42.company.document;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.document.DocumentRepository.CleanupTarget;

/**
 * 기업 문서 PDF 변환 상태(ERD 157)와 변환본 파일(076). 작업은 선점(lease_token)한 행에만 결과를 쓴다.
 */
@Repository
public class DocumentPreviewRepository {

	static final String RETENTION_POLICY = "company-document-preview-v1";

	private final NamedParameterJdbcTemplate jdbc;

	DocumentPreviewRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 업로드 완료와 같은 트랜잭션에서 변환 대기로 넣는다. */
	void enqueue(UUID documentId) {
		jdbc.update("""
			INSERT INTO company_document_previews (company_document_id, preview_status)
			VALUES (:id, 'PENDING')
			ON CONFLICT (company_document_id) DO NOTHING
			""", new MapSqlParameterSource("id", documentId));
	}

	/**
	 * 선점이 만료된 진행 중 행 가운데 이미 시도 상한에 닿은 것을 변환 없이 FAILED로 끝내고 선점을 푼다. 시도 중에 작업이
	 * 거듭 중단되면(서버 재시작 등) 상한을 넘겨 다시 변환하지 않게 한다. 다시 처리(6.12C)로 대기에 되돌릴 수 있다.
	 *
	 * @return FAILED로 끝낸 행 수
	 */
	int failInterrupted(Instant now, int maxAttempts, String errorCode) {
		return jdbc.update("""
			UPDATE company_document_previews
			SET preview_status = 'FAILED', lease_token = NULL, lease_expires_at = NULL, last_error_code = :code
			WHERE preview_status = 'PROCESSING' AND lease_expires_at < :now AND attempt_count >= :maxAttempts
			""", new MapSqlParameterSource().addValue("now", Timestamp.from(now)).addValue("maxAttempts", maxAttempts)
			.addValue("code", errorCode));
	}

	/**
	 * 차례가 된 한 건을 선점한다. 대기 중이거나 선점이 만료된 진행 중 행이고, 시도 수가 상한 미만이며, 문서가 남아 있고
	 * 원본이 저장된 것만. 선점할 때 시도 수를 1 늘린다(작업이 중간에 죽어도 횟수에 들어간다).
	 */
	Optional<ClaimedPreview> claimDue(Instant now, Instant leaseUntil, int maxAttempts) {
		return claimDue(now, leaseUntil, maxAttempts, false);
	}

	/** {@link #claimDue}와 같되 HWP만(PDF 변환기가 없거나 쉬는 서버에서 AI SDK 경로만 돌 때). */
	Optional<ClaimedPreview> claimHwpDue(Instant now, Instant leaseUntil, int maxAttempts) {
		return claimDue(now, leaseUntil, maxAttempts, true);
	}

	private Optional<ClaimedPreview> claimDue(Instant now, Instant leaseUntil, int maxAttempts, boolean onlyHwp) {
		return jdbc.query("""
			WITH due AS (
			    SELECT p.company_document_id
			    FROM company_document_previews p
			    JOIN company_documents d ON d.id = p.company_document_id
			    JOIN company_file_objects f ON f.id = d.company_file_object_id
			    WHERE p.preview_status IN ('PENDING', 'PROCESSING') AND p.next_attempt_at <= :now
			      AND (p.lease_expires_at IS NULL OR p.lease_expires_at < :now) AND p.attempt_count < :maxAttempts
			      AND d.document_status <> 'DELETED' AND f.storage_status = 'STORED'
			      AND (:onlyHwp = false OR f.file_format = 'HWP')
			    ORDER BY p.next_attempt_at, p.company_document_id
			    LIMIT 1
			    FOR UPDATE OF p SKIP LOCKED
			), claimed AS (
			    UPDATE company_document_previews p
			    SET preview_status = 'PROCESSING', attempt_count = p.attempt_count + 1, lease_token = :token,
			        lease_expires_at = :leaseUntil
			    FROM due
			    WHERE p.company_document_id = due.company_document_id
			    RETURNING p.company_document_id, p.attempt_count, p.lease_token
			)
			SELECT c.company_document_id, c.attempt_count, c.lease_token, f.storage_uri, f.file_format
			FROM claimed c
			JOIN company_documents d ON d.id = c.company_document_id
			JOIN company_file_objects f ON f.id = d.company_file_object_id
			""", new MapSqlParameterSource().addValue("now", Timestamp.from(now))
			.addValue("leaseUntil", Timestamp.from(leaseUntil)).addValue("token", UUID.randomUUID())
			.addValue("maxAttempts", maxAttempts).addValue("onlyHwp", onlyHwp),
			(rs, rowNum) -> new ClaimedPreview(rs.getObject("company_document_id", UUID.class),
				rs.getObject("lease_token", UUID.class), rs.getInt("attempt_count"), rs.getString("storage_uri"),
				DocumentFormat.valueOf(rs.getString("file_format")))).stream().findFirst();
	}

	/**
	 * 변환 완료. 선점이 그대로이고 문서가 지워지지 않았을 때만 쓴다.
	 *
	 * @return 썼으면 true. 선점을 잃었거나 문서가 지워졌으면 false
	 */
	boolean complete(ClaimedPreview preview, UUID fileId) {
		return jdbc.update("""
			UPDATE company_document_previews p
			SET preview_status = 'READY', company_file_object_id = :fileId, lease_token = NULL, lease_expires_at = NULL,
			    last_error_code = NULL
			WHERE p.company_document_id = :id AND p.lease_token = :token
			  AND EXISTS (SELECT 1 FROM company_documents d WHERE d.id = p.company_document_id
			                AND d.document_status <> 'DELETED')
			""", lease(preview).addValue("fileId", fileId)) == 1;
	}

	/**
	 * 실패·미룸 기록. 선점을 풀고 상태·다음 시각·사유를 남긴다.
	 *
	 * @param status       PENDING(다시 함) 또는 FAILED
	 * @param uncount      선점 때 늘린 시도 수를 되돌릴지(설정 오류·자리 없음은 세지 않는다)
	 */
	boolean release(ClaimedPreview preview, String status, boolean uncount, Instant nextAttemptAt, String errorCode) {
		return jdbc.update("""
			UPDATE company_document_previews
			SET preview_status = :status, attempt_count = attempt_count - :uncount, next_attempt_at = :next,
			    last_error_code = :code, lease_token = NULL, lease_expires_at = NULL
			WHERE company_document_id = :id AND lease_token = :token
			""", lease(preview).addValue("status", status).addValue("uncount", uncount ? 1 : 0)
			.addValue("next", Timestamp.from(nextAttemptAt)).addValue("code", errorCode)) == 1;
	}

	/**
	 * 문서 삭제(6.12B)·이탈 기업 정리. 문서를 잠근 트랜잭션에서 변환 행을 지우고 변환본 파일을 돌려준다.
	 * 작업자가 먼저 READY를 썼으면 그 행 잠금을 기다린 뒤 새 파일을 받는다.
	 *
	 * @return 지울 변환본 파일. 변환 전이거나 변환 대상이 아니면 비어 있다
	 */
	Optional<CleanupTarget> removeForDocument(UUID documentId) {
		return jdbc.query("""
			WITH removed AS (
			    DELETE FROM company_document_previews WHERE company_document_id = :id
			    RETURNING company_file_object_id
			)
			SELECT f.id, f.storage_uri
			FROM removed r
			JOIN company_file_objects f ON f.id = r.company_file_object_id
			""", new MapSqlParameterSource("id", documentId),
			(rs, rowNum) -> new CleanupTarget(rs.getObject("id", UUID.class), rs.getString("storage_uri")))
			.stream().findFirst();
	}

	/**
	 * 다시 처리(6.12C). 변환이 실패로 끝났으면 횟수를 처음으로 돌려 바로 대기에 넣는다.
	 *
	 * @return 다시 넣었으면 true. 실패가 아니거나 변환 대상이 아니면 false
	 */
	public boolean requeueFailed(UUID documentId, Instant now) {
		return jdbc.update("""
			UPDATE company_document_previews
			SET preview_status = 'PENDING', attempt_count = 0, next_attempt_at = :now, last_error_code = NULL,
			    native_ai_job_id = NULL, native_request_id = gen_random_uuid()
			WHERE company_document_id = :id AND preview_status = 'FAILED'
			""", new MapSqlParameterSource("id", documentId).addValue("now", Timestamp.from(now))) == 1;
	}

	private static MapSqlParameterSource lease(ClaimedPreview preview) {
		return new MapSqlParameterSource("id", preview.documentId()).addValue("token", preview.leaseToken());
	}

	/**
	 * @param attempts   이번 선점까지 센 시도 수
	 * @param storageUri 원본 저장 위치
	 * @param format     원본 형식
	 */
	record ClaimedPreview(UUID documentId, UUID leaseToken, int attempts, String storageUri, DocumentFormat format) {
	}

	/**
	 * HWP PDF를 받을 AI 작업. 원본 보기 전용 작업(157 native_ai_job_id)이 있으면 그것, 없으면 같은 원문·내용 버전의 최신 값
	 * 추출 작업(075). 없으면 비어 있다(전용으로 접수할 차례).
	 */
	Optional<HwpJob> hwpJob(UUID documentId) {
		MapSqlParameterSource params = new MapSqlParameterSource("id", documentId);
		Optional<HwpJob> nativeJob = jdbc.query("""
			SELECT p.native_ai_job_id, f.content_hash
			FROM company_document_previews p
			JOIN company_documents d ON d.id = p.company_document_id
			JOIN company_file_objects f ON f.id = d.company_file_object_id
			WHERE d.id = :id AND d.document_status <> 'DELETED' AND p.native_ai_job_id IS NOT NULL
			""", params, (rs, rowNum) -> new HwpJob(rs.getString(1), rs.getString(2), true)).stream().findFirst();
		if (nativeJob.isPresent()) {
			return nativeJob;
		}
		return jdbc.query("""
			SELECT r.ai_job_id, r.file_hash
			FROM company_document_extraction_runs r
			JOIN company_documents d ON d.id = r.company_document_id
			JOIN company_file_objects f ON f.id = d.company_file_object_id
			WHERE d.id = :id AND d.document_status <> 'DELETED' AND r.content_version = d.content_version
			  AND r.file_hash = f.content_hash AND r.ai_job_id IS NOT NULL
			ORDER BY r.attempt_no DESC
			LIMIT 1
			""", params, (rs, rowNum) -> new HwpJob(rs.getString("ai_job_id"), rs.getString("file_hash"), false))
			.stream().findFirst();
	}

	/** 원본 보기 전용 접수에 쓸 원문. 지워졌거나 저장이 끝나지 않았거나 HWP가 아니면 비어 있다. */
	Optional<HwpSource> hwpSource(UUID documentId) {
		return jdbc.query("""
			SELECT d.company_id, d.content_version, f.storage_uri, f.byte_size, f.content_hash, p.native_request_id
			FROM company_documents d
			JOIN company_file_objects f ON f.id = d.company_file_object_id
			JOIN company_document_previews p ON p.company_document_id = d.id
			WHERE d.id = :id AND d.document_status <> 'DELETED' AND f.storage_status = 'STORED'
			  AND f.file_format = 'HWP'
			""", new MapSqlParameterSource("id", documentId),
			(rs, rowNum) -> new HwpSource(rs.getObject(1, UUID.class), rs.getLong(2), rs.getString(3), rs.getLong(4),
				rs.getString(5), rs.getObject(6, UUID.class))).stream().findFirst();
	}

	/** 접수한 전용 작업 ID를 묶는다. 선점이 그대로일 때만. */
	boolean bindNativeJob(ClaimedPreview preview, String aiJobId) {
		return jdbc.update("""
			UPDATE company_document_previews SET native_ai_job_id = :job
			WHERE company_document_id = :id AND lease_token = :token
			""", lease(preview).addValue("job", aiJobId)) == 1;
	}

	/** 전용 작업 결과가 만료돼 작업 ID를 비우고 요청 ID를 새로 만든다(다음 차례에 새로 접수). 선점이 그대로일 때만. */
	boolean rotateNativeJob(ClaimedPreview preview) {
		return jdbc.update("""
			UPDATE company_document_previews SET native_ai_job_id = NULL, native_request_id = gen_random_uuid()
			WHERE company_document_id = :id AND lease_token = :token
			""", lease(preview)) == 1;
	}

	/**
	 * @param aiJobId    AI 작업 ID
	 * @param fileSha256 원문 SHA-256(AI가 돌려준 PDF의 원문과 대조)
	 * @param nativeJob  원본 보기 전용 작업이면 true, 값 추출 작업이면 false
	 */
	record HwpJob(String aiJobId, String fileSha256, boolean nativeJob) {
	}

	/** @param nativeRequestId 원본 보기 전용 접수의 요청 ID(157 native_request_id) */
	record HwpSource(UUID companyId, long contentVersion, String storageUri, long byteSize, String fileSha256,
		UUID nativeRequestId) {
	}
}
