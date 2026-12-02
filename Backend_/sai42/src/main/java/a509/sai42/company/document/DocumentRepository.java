package a509.sai42.company.document;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.user.UserDisplayNames;

/**
 * 기업 문서(075)와 파일(076). 조회는 삭제된 문서를 읽지 않는다.
 */
@Repository
public class DocumentRepository {

	private static final String SELECT = """
		SELECT d.id, d.display_name, d.original_name, d.document_type, d.document_status, d.uploaded_at,
		       d.uploaded_by_user_id, f.file_format, f.byte_size, f.storage_uri, f.storage_status,
		       %s AS uploader_name,
		       r.id AS run_id, r.run_status, r.error_code AS run_error_code, r.item_count,
		       r.confirmation_status, r.wait_reason, pv.preview_status, pf.storage_uri AS preview_storage_uri
		FROM company_documents d
		JOIN users u ON u.id = d.uploaded_by_user_id
		LEFT JOIN company_file_objects f ON f.id = d.company_file_object_id
		-- 최신 처리 시도(077). 처리 상태·다음 행동은 이 시도로 판단한다
		LEFT JOIN LATERAL (
		    SELECT x.id, x.run_status, x.error_code, x.item_count, x.confirmation_status, x.wait_reason
		    FROM company_document_extraction_runs x
		    WHERE x.company_document_id = d.id
		    ORDER BY x.attempt_no DESC
		    LIMIT 1
		) r ON TRUE
		-- 원본 보기용 PDF 변환(157)과 변환본 파일(076)
		LEFT JOIN company_document_previews pv ON pv.company_document_id = d.id
		LEFT JOIN company_file_objects pf ON pf.id = pv.company_file_object_id
		WHERE d.company_id = :companyId AND d.document_status <> 'DELETED'
		""".formatted(UserDisplayNames.sql("u"));

	// 076 retention_policy_version(보관 정책 판). 정책이 바뀌면 올린다
	private static final String RETENTION_POLICY = "company-document-v1";
	// 정리 작업이 지운 업로드 예약의 076 deletion_reason
	static final String UPLOAD_ABANDONED = "UPLOAD_ABANDONED";

	private final NamedParameterJdbcTemplate jdbc;

	DocumentRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 최신 업로드순(같은 시각이면 ID 역순) 한 페이지.
	 *
	 * @param documentType 종류 필터. 없으면 null
	 * @param keyword      표시 이름·원본 이름에 들어간 글자(대소문자 무시). 없으면 null
	 * @param after        이전 페이지의 마지막 문서. 첫 페이지면 null
	 * @param limit        읽을 개수(다음 페이지 여부를 보려고 한 개 더 읽는다)
	 */
	List<Row> find(UUID companyId, DocumentType documentType, String keyword, Position after, int limit) {
		return jdbc.query(SELECT + """
				  AND (CAST(:type AS text) IS NULL OR d.document_type = :type)
				  AND (CAST(:pattern AS text) IS NULL OR d.display_name ILIKE :pattern OR d.original_name ILIKE :pattern)
				  AND (CAST(:afterAt AS timestamptz) IS NULL OR (d.uploaded_at, d.id) < (:afterAt, :afterId))
				ORDER BY d.uploaded_at DESC, d.id DESC
				LIMIT :limit
				""", params(companyId)
				.addValue("type", documentType == null ? null : documentType.name())
				.addValue("pattern", keyword == null ? null : "%" + escapeLike(keyword) + "%")
				.addValue("afterAt", after == null ? null : Timestamp.from(after.uploadedAt()))
				.addValue("afterId", after == null ? null : after.id())
				.addValue("limit", limit),
			ROW);
	}

	Optional<Row> findOne(UUID companyId, UUID documentId) {
		return jdbc.query(SELECT + " AND d.id = :id", params(companyId).addValue("id", documentId), ROW).stream()
			.findFirst();
	}

	/**
	 * 처리 시도 하나의 값 후보(078, 필드 하나가 한 행)와 그 후보의 확인 기록(079 최신)·반영한 보완 항목(050).
	 * 확인은 AI 후보 단위라 같은 후보의 행 중 하나에만 확인 기록이 붙는다.
	 */
	List<CandidateRow> candidateRows(UUID runId) {
		return jdbc.query("""
			SELECT v.field_code, COALESCE(v.proposed_value_json, '{}')::text AS proposed, v.raw_text,
			       COALESCE(v.location_json, '{}')::text AS location,
			       v.proposal_status, v.candidate_id, rv.review_result, s.item_id
			FROM company_document_extracted_values v
			LEFT JOIN LATERAL (
			    SELECT r.id, r.review_result FROM company_document_value_reviews r
			    WHERE r.company_document_extracted_value_id = v.id
			    ORDER BY r.reviewed_at DESC, r.id DESC
			    LIMIT 1
			) rv ON TRUE
			LEFT JOIN user_supplements s ON s.company_document_value_review_id = rv.id
			WHERE v.company_document_extraction_run_id = :runId
			ORDER BY v.item_order, v.field_code
			""", new MapSqlParameterSource("runId", runId), (rs, rowNum) -> new CandidateRow(rs.getString("field_code"),
			rs.getString("proposed"), rs.getString("raw_text"), rs.getString("location"),
			rs.getString("proposal_status"), rs.getString("candidate_id"), rs.getString("review_result"),
			rs.getObject("item_id", UUID.class)));
	}

	// 업로드(6.12). 예약 → 저장소 업로드 → 조건부 완료(`company`·`notice` 공통 규칙, ERD 076)

	/**
	 * 076 업로드 예약. 저장소 업로드 전에 커밋해 저장 키를 남긴다(정리 작업이 오래된 예약을 지운다).
	 */
	void reserveFile(NewFile file) {
		reserveFile(file, RETENTION_POLICY);
	}

	/**
	 * 보존 정책을 정해 076 예약(원본 보기용 변환본 PDF 등).
	 */
	public void reserveFile(NewFile file, String retentionPolicy) {
		jdbc.update("""
			INSERT INTO company_file_objects (id, storage_uri, content_hash, hash_algorithm, byte_size, mime_type,
			    storage_status, retention_policy_version, file_format)
			VALUES (:id, :uri, :hash, 'SHA-256', :size, :mimeType, 'UPLOAD_PENDING', :retention, :format)
			""", new MapSqlParameterSource().addValue("id", file.id()).addValue("uri", file.storageUri())
			.addValue("hash", file.contentHash()).addValue("size", file.byteSize()).addValue("mimeType", file.mimeType())
			.addValue("retention", retentionPolicy).addValue("format", file.format().name()));
	}

	/**
	 * 업로드 완료. 아직 예약 상태일 때만 바꾼다(정리 작업이 먼저 가져갔으면 0).
	 */
	public boolean markStored(UUID fileId) {
		return jdbc.update("""
			UPDATE company_file_objects SET storage_status = 'STORED'
			WHERE id = :id AND storage_status = 'UPLOAD_PENDING'
			""", new MapSqlParameterSource("id", fileId)) == 1;
	}

	/**
	 * 완료 전환이 0행일 때 다시 읽는 현재 상태와 연결된 문서.
	 */
	Optional<FileState> fileState(UUID fileId) {
		return jdbc.query("""
			SELECT f.storage_status, d.id AS document_id
			FROM company_file_objects f
			LEFT JOIN company_documents d ON d.company_file_object_id = f.id
			WHERE f.id = :id
			""", new MapSqlParameterSource("id", fileId), (rs, rowNum) -> new FileState(rs.getString("storage_status"),
			rs.getObject("document_id", UUID.class))).stream().findFirst();
	}

	/**
	 * 늦은 업로드의 보상 삭제가 실패했을 때 정리가 끝난 예약을 다시 정리 대상으로 돌린다(공통 규칙의 유일한 역방향 예외).
	 */
	public void reopenAbandoned(UUID fileId) {
		jdbc.update("""
			UPDATE company_file_objects SET storage_status = 'DELETE_FAILED'
			WHERE id = :id AND storage_status = 'DELETED' AND deletion_reason = :reason
			""", new MapSqlParameterSource("id", fileId).addValue("reason", UPLOAD_ABANDONED));
	}

	// 정리 작업(`company`·`notice` 공통 규칙, 076만): 오래된 예약과 멈춘·실패한 삭제를 선점해 저장소에서 지운다

	/**
	 * 정리 대상을 DELETE_PENDING으로 선점한다(한 문장이라 바로 커밋된다). 예약에서 넘어온 행은 삭제 사유를 업로드 포기로 적는다.
	 * 선점하면 updated_at이 갱신돼 다른 실행은 대기 시간 동안 건드리지 않는다.
	 *
	 * @param before 이 시각 전에 만든 예약, 이 시각 전에 마지막으로 바뀐 삭제 대기·실패만 고른다
	 */
	List<CleanupTarget> claimForCleanup(Instant before, int limit) {
		return jdbc.query("""
			WITH picked AS (
			    SELECT id FROM company_file_objects
			    WHERE (storage_status = 'UPLOAD_PENDING' AND created_at < :before)
			       OR (storage_status IN ('DELETE_PENDING', 'DELETE_FAILED') AND updated_at < :before)
			    ORDER BY created_at, id
			    LIMIT :limit
			    FOR UPDATE SKIP LOCKED
			)
			UPDATE company_file_objects f
			SET storage_status = 'DELETE_PENDING',
			    deletion_reason = CASE WHEN f.storage_status = 'UPLOAD_PENDING' THEN :abandoned ELSE f.deletion_reason END
			FROM picked
			WHERE f.id = picked.id
			RETURNING f.id, f.storage_uri
			""", new MapSqlParameterSource().addValue("before", Timestamp.from(before)).addValue("limit", limit)
			.addValue("abandoned", UPLOAD_ABANDONED),
			(rs, rowNum) -> new CleanupTarget(rs.getObject("id", UUID.class), rs.getString("storage_uri")));
	}

	void markDeleted(UUID fileId, Instant deletedAt) {
		jdbc.update("""
			UPDATE company_file_objects SET storage_status = 'DELETED', deleted_at = :deletedAt
			WHERE id = :id AND storage_status = 'DELETE_PENDING'
			""", new MapSqlParameterSource("id", fileId).addValue("deletedAt", Timestamp.from(deletedAt)));
	}

	void markDeleteFailed(UUID fileId) {
		jdbc.update("""
			UPDATE company_file_objects SET storage_status = 'DELETE_FAILED'
			WHERE id = :id AND storage_status = 'DELETE_PENDING'
			""", new MapSqlParameterSource("id", fileId));
	}

	// 문서 삭제(6.12B)

	/** 지우지 않은 문서 전부(마지막 회원이 떠난 기업 정리). */
	List<UUID> findUndeletedIds(UUID companyId) {
		return jdbc.queryForList("""
			SELECT id FROM company_documents WHERE company_id = :companyId AND document_status <> 'DELETED'
			ORDER BY uploaded_at, id
			""", params(companyId), UUID.class);
	}

	/**
	 * 지울 문서를 잠그고 읽는다(같은 문서 삭제·다시 처리가 겹치지 않게). 없거나 삭제된 문서·다른 기업이면 empty.
	 */
	Optional<DeletionTarget> lockForDelete(UUID companyId, UUID documentId) {
		return jdbc.query("""
			SELECT d.content_version, d.company_file_object_id, f.storage_uri
			FROM company_documents d
			LEFT JOIN company_file_objects f ON f.id = d.company_file_object_id
			WHERE d.id = :id AND d.company_id = :companyId AND d.document_status <> 'DELETED'
			FOR UPDATE OF d
			""", params(companyId).addValue("id", documentId), (rs, rowNum) -> new DeletionTarget(
			rs.getLong("content_version"),
			rs.getObject("company_file_object_id", UUID.class), rs.getString("storage_uri"))).stream().findFirst();
	}

	/**
	 * 문서를 DELETED로 바꾼다. AI 색인은 등록한 적이 없으면 바로 DELETED, 그 밖에는 DELETE_PENDING(색인 작업이 AI에서 지움).
	 * 진행 중이던 색인 전용 재파싱은 버린다(결과는 상태가 REFRESHING일 때만 쓴다).
	 */
	void markDocumentDeleted(UUID documentId, UUID deletedBy, String reason, Instant now) {
		jdbc.update("""
			UPDATE company_documents
			SET document_status = 'DELETED', deleted_at = :now, deletion_reason = :reason, deleted_by_user_id = :deletedBy,
			    index_status = CASE WHEN index_status = 'NOT_REQUESTED' THEN 'DELETED' ELSE 'DELETE_PENDING' END,
			    index_next_retry_at = CASE WHEN index_status = 'NOT_REQUESTED' THEN NULL ELSE CAST(:now AS timestamptz) END,
			    index_refresh_service_job_id = NULL, index_refresh_attempt_no = NULL, index_refresh_ai_job_id = NULL,
			    index_refresh_started_at = NULL
			WHERE id = :id
			""", new MapSqlParameterSource("id", documentId).addValue("reason", reason).addValue("deletedBy", deletedBy)
			.addValue("now", Timestamp.from(now)));
	}

	/**
	 * 진행 중인 AI 처리 시도를 취소하고(점유 해제), 모든 시도의 문서 본문(파싱 결과·GMS 응답 원문)을 비운다. 후보(078)·확인
	 * 기록(079)과 시도 행은 남긴다. 파싱 결과 ID·지문·원문은 함께 비운다(ck_extraction_runs_parse_result).
	 */
	void cancelAndPurgeRuns(UUID documentId, Instant now) {
		MapSqlParameterSource params = new MapSqlParameterSource("id", documentId).addValue("now", Timestamp.from(now));
		jdbc.update("""
			UPDATE company_document_extraction_runs
			SET run_status = 'CANCELLED', error_code = 'DOCUMENT_DELETED', completed_at = :now, next_poll_at = NULL,
			    lease_token = NULL, lease_expires_at = NULL
			WHERE company_document_id = :id AND run_status IN ('QUEUED', 'PROCESSING')
			""", params);
		jdbc.update("""
			UPDATE company_document_extraction_runs
			SET parse_result_id = NULL, parse_result_sha256 = NULL, parse_result_json = NULL, model_response_json = NULL
			WHERE company_document_id = :id AND (parse_result_json IS NOT NULL OR model_response_json IS NOT NULL)
			""", params);
	}

	/** 저장 파일을 삭제 대기로 둔다(커밋 뒤 바로 지우고, 실패하면 정리 작업이 다시 한다). */
	void markFileDeletePending(UUID fileId, String reason) {
		jdbc.update("""
			UPDATE company_file_objects SET storage_status = 'DELETE_PENDING', deletion_reason = :reason
			WHERE id = :id AND storage_status = 'STORED'
			""", new MapSqlParameterSource("id", fileId).addValue("reason", reason));
	}

	/**
	 * 파기할 파일을 삭제 대기로 두고 지울 대상을 돌려준다(소속 확인 서류 파기). 저장됨·삭제 실패·멈춘 삭제 대기 모두 다시 잡는다.
	 * 한 문장이라 바로 커밋된다.
	 *
	 * @return 지울 대상. 이미 지웠거나 행이 없으면 빈 값
	 */
	public Optional<CleanupTarget> markForDisposal(UUID fileId, String reason) {
		return jdbc.query("""
			UPDATE company_file_objects SET storage_status = 'DELETE_PENDING', deletion_reason = :reason
			WHERE id = :id AND storage_status IN ('STORED', 'DELETE_PENDING', 'DELETE_FAILED')
			RETURNING id, storage_uri
			""", new MapSqlParameterSource("id", fileId).addValue("reason", reason),
			(rs, rowNum) -> new CleanupTarget(rs.getObject("id", UUID.class), rs.getString("storage_uri")))
			.stream().findFirst();
	}

	void insertDocument(NewDocument document) {
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
			    original_name, display_name, uploaded_at, document_status)
			VALUES (:id, :companyId, :userId, :fileId, :type, :originalName, :displayName, :uploadedAt, 'UPLOADED')
			""", new MapSqlParameterSource().addValue("id", document.id()).addValue("companyId", document.companyId())
			.addValue("userId", document.uploaderId()).addValue("fileId", document.fileId())
			.addValue("type", document.documentType().name()).addValue("originalName", document.originalName())
			.addValue("displayName", document.displayName())
			.addValue("uploadedAt", Timestamp.from(document.uploadedAt())));
	}

	private static MapSqlParameterSource params(UUID companyId) {
		return new MapSqlParameterSource("companyId", companyId)
			;
	}

	// ILIKE 기본 이스케이프 문자(\)로 %·_를 글자로 찾는다
	private static String escapeLike(String keyword) {
		return keyword.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
	}

	private static final RowMapper<Row> ROW = (rs, rowNum) -> {
		String format = rs.getString("file_format");
		UUID runId = rs.getObject("run_id", UUID.class);
		String previewStatus = rs.getString("preview_status");
		return new Row(rs.getObject("id", UUID.class), rs.getString("display_name"), rs.getString("original_name"),
			DocumentType.valueOf(rs.getString("document_type")), rs.getString("document_status"),
			rs.getTimestamp("uploaded_at").toInstant(), rs.getObject("uploaded_by_user_id", UUID.class),
			rs.getString("uploader_name"), format == null ? null : DocumentFormat.valueOf(format),
			rs.getObject("byte_size", Long.class), rs.getString("storage_uri"), rs.getString("storage_status"),
			runId == null ? null : new LatestRun(runId,
				rs.getString("run_status"), rs.getString("run_error_code"), rs.getObject("item_count", Integer.class),
				rs.getString("confirmation_status"), rs.getString("wait_reason")),
			previewStatus == null ? null : new Preview(previewStatus, rs.getString("preview_storage_uri")));
	};

	/**
	 * @param format        파일 형식(076). 파일이 아직 없으면 null
	 * @param byteSize      파일 크기. 파일이 아직 없으면 null
	 * @param storageUri    저장 위치 {영역}/{키}. 파일이 아직 없으면 null
	 * @param storageStatus 076 저장 상태(STORED만 열 수 있다). 파일이 아직 없으면 null
	 * @param latestRun     최신 처리 시도(077). 아직 처리를 시작하지 않았으면 null
	 * @param preview       원본 보기용 PDF 변환(157). 변환 대상이 아니면(PDF·이미지) null
	 */
	record Row(UUID id, String displayName, String originalName, DocumentType documentType, String documentStatus,
			   Instant uploadedAt, UUID uploaderId, String uploaderName, DocumentFormat format, Long byteSize,
			   String storageUri, String storageStatus, LatestRun latestRun, Preview preview) {

		Position position() {
			return new Position(uploadedAt, id);
		}
	}

	/**
	 * @param runId     077 id = processingJobId(extractionId)
	 * @param errorCode 실패·미지원 사유. 아니면 null
	 * @param itemCount 후보 수. 추출 전·실패면 null
	 */
	/**
	 * @param waitReason GMS 예산 대기 사유(077 wait_reason). 기다리지 않으면 null
	 */
	record LatestRun(UUID runId, String runStatus, String errorCode, Integer itemCount, String confirmationStatus,
					 String waitReason) {

		LatestRun(UUID runId, String runStatus, String errorCode, Integer itemCount, String confirmationStatus) {
			this(runId, runStatus, errorCode, itemCount, confirmationStatus, null);
		}
	}

	/**
	 * @param status     157 preview_status(PENDING·PROCESSING·READY·FAILED)
	 * @param storageUri 변환본 PDF 저장 위치. READY가 아니면 null
	 */
	record Preview(String status, String storageUri) {
	}

	/**
	 * 078 한 행과 그 행에 붙은 확인 결과.
	 *
	 * @param fieldCode     후보 종류.필드(예: PROJECT.title)
	 * @param proposedJson  {value, fieldStatus, reviewReasons, rejectedReason, candidateId, candidateStatus}. 없으면 {}
	 * @param locationJson  근거 위치. 없으면 {}
	 * @param candidateId   필드 후보 ID
	 * @param reviewResult  최신 확인 결과(ACCEPT·CORRECT·REJECT). 이 행에 확인 기록이 없으면 null
	 * @param profileItemId 확인으로 만든 보완 항목 ID. 없으면 null
	 */
	record CandidateRow(String fieldCode, String proposedJson, String rawText, String locationJson,
						String proposalStatus, String candidateId, String reviewResult, UUID profileItemId) {
	}

	/**
	 * 목록 위치(정렬 키).
	 */
	record Position(Instant uploadedAt, UUID id) {
	}

	/**
	 * @param storageUri 저장 위치 {영역}/{키}
	 * @param mimeType   클라이언트가 보낸 Content-Type(참고용, 형식 판정에 쓰지 않는다). 없으면 null
	 */
	public record NewFile(UUID id, String storageUri, String contentHash, long byteSize, String mimeType,
				   DocumentFormat format) {
	}

	record NewDocument(UUID id, UUID companyId, UUID uploaderId, UUID fileId, DocumentType documentType,
					   String originalName, String displayName, Instant uploadedAt) {
	}

	/**
	 * @param documentId 이 파일에 연결된 문서. 없으면 null
	 */
	record FileState(String storageStatus, UUID documentId) {
	}

	/**
	 * @param fileId     저장 파일(076). 파일이 없으면 null
	 * @param storageUri 저장 위치. 파일이 없으면 null
	 */
	record DeletionTarget(long contentVersion, UUID fileId, String storageUri) {
	}

	/**
	 * @param storageUri 저장 위치 {영역}/{키}. 없으면 null
	 */
	public record CleanupTarget(UUID fileId, String storageUri) {
	}
}
