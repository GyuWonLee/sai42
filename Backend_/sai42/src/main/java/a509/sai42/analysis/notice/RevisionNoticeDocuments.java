package a509.sai42.analysis.notice;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.analysis.input.StoredNoticeAssessmentDocumentSource;
import a509.sai42.analysis.input.StoredNoticeAssessmentDocumentSource.StoredDocument;

/**
 * 원문 추출 모드(11-17)의 첨부 문서 목록: BE2 채택·파싱 없이 공고 버전(신청 단위면 부모 공고 버전)에 S3로 내려받은 첨부를
 * <b>역할과 무관하게 모두</b> 고른다(BE2 채택 모드의 입력 선정 규칙 "살아 있는 문서 전체"와 같은 범위).
 * <ul>
 *   <li>006 문서 ACTIVE·DOWNLOADED, 007 저장 객체 STORED·SHA-256·만료 전, 006 해시 = 007 해시.</li>
 *   <li>PDF는 그대로, 그 밖(HWP·HWPX·DOCX 등)은 같은 원본 해시로 만든 READY 변환 PDF(첨부 보기 변환본)가 있으면 그 PDF를 보낸다.
 *       BE2 파싱 본문은 쓰지 않는다.</li>
 *   <li>변환 PDF가 없거나 파일 수·바이트 예산을 넘는 문서는 뺀다.</li>
 *   <li>순서: 공고서(STANDARD_NOTICE), 규격서(SPECIFICATION_ATTACHMENT), 그 밖의 역할. 같은 역할은 파일 이름 순.</li>
 * </ul>
 * 공고 품질 차단(요청 버전·부모 공고 버전 중 하나라도 overall_status BLOCKED)이나 취소 공고(record_status CANCELLED)면 목록이 비어
 * 1단계를 부르지 않는다(BE2 고정 문서 포트·분석 공고 어댑터와 같은 기준).
 * <p>BE2 표를 읽기만 한다. 바이트 대조·서명 URL은 {@link StoredNoticeAssessmentDocumentSource}가 그대로 한다.
 * 현재 공고 버전의 첨부 PDF 목록을 직접 조회한다. 목록 조회 포트가 제공되면 해당 포트로 전환한다.</p>
 */
public final class RevisionNoticeDocuments implements StoredNoticeAssessmentDocumentSource.References {

	/** 파일로 보내는 문서 하나와 원래 파일 이름(8.2 인용 표시용). */
	public record Named(StoredDocument document, String fileName) {}

	private final NamedParameterJdbcTemplate jdbc;
	private final Clock clock;
	private final int maxFiles;
	private final long maxBytes;

	public RevisionNoticeDocuments(NamedParameterJdbcTemplate jdbc, Clock clock, int maxFiles, long maxBytes) {
		this.jdbc = jdbc;
		this.clock = clock;
		this.maxFiles = maxFiles;
		this.maxBytes = maxBytes;
	}

	/** 묶음·포인터는 쓰지 않는다(채택 없는 목록). {@link StoredNoticeAssessmentDocumentSource}의 자리값일 뿐이다. */
	@Override
	public List<StoredDocument> findAuthorizedFixedDocuments(UUID noticeVersionId, UUID bundleId, long pointerSeq) {
		return named(noticeVersionId).stream().map(Named::document).toList();
	}

	/** 첨부가 속한 공고 버전(신청 단위면 부모 공고 버전). 공고 추출 행도 이 버전으로 남는다. 없는 버전이면 예외. */
	public UUID documentRevision(UUID noticeVersionId) {
		return revision(noticeVersionId).orElseThrow(() -> new IllegalStateException("Unknown notice version"));
	}

	private Optional<UUID> revision(UUID noticeVersionId) {
		return jdbc.query("SELECT COALESCE(parent_opportunity_revision_id, id) FROM opportunity_revision WHERE id=:rev",
			new MapSqlParameterSource("rev", noticeVersionId), (rs, n) -> rs.getObject(1, UUID.class)).stream().findFirst();
	}

	/**
	 * 분석할 수 있는 공고인지: 요청 버전과 부모 공고 버전(신청 단위) 가운데 품질 BLOCKED가 하나도 없고, 그 버전들의 공고·신청 단위가
	 * 취소(CANCELLED)가 아니다. 없는 버전이면 false.
	 */
	public boolean available(UUID noticeVersionId) {
		List<Boolean> result = jdbc.query("""
			SELECT count(*) > 0 AND NOT bool_or(r.overall_status::text = 'BLOCKED') AND NOT bool_or(o.record_status::text = 'CANCELLED')
			FROM opportunity_revision q
			JOIN opportunity_revision r ON r.id IN (q.id, COALESCE(q.parent_opportunity_revision_id, q.id))
			JOIN opportunity o ON o.id = r.opportunity_id
			WHERE q.id = :rev
			""", new MapSqlParameterSource("rev", noticeVersionId), (rs, n) -> rs.getBoolean(1));
		return !result.isEmpty() && Boolean.TRUE.equals(result.getFirst());
	}

	public List<Named> named(UUID noticeVersionId) {
		Optional<UUID> revision = revision(noticeVersionId);
		if (revision.isEmpty() || !available(noticeVersionId)) return List.of();
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT d.id AS document_id, d.document_role::text AS role, d.original_name, d.content_hash,
			       o.storage_uri, o.content_hash AS object_hash, o.byte_size, o.mime_type,
			       po.storage_uri AS pdf_uri, po.content_hash AS pdf_hash, po.byte_size AS pdf_size
			FROM document d
			JOIN stored_object o ON o.id = d.stored_object_id AND o.storage_status = 'STORED' AND o.hash_algorithm = 'SHA-256'
			     AND (o.expires_at IS NULL OR o.expires_at > :now)
			LEFT JOIN notice_document_preview pv ON pv.document_id = d.id AND pv.preview_status = 'READY' AND pv.source_sha256 = d.content_hash
			LEFT JOIN stored_object po ON po.id = pv.stored_object_id AND po.storage_status = 'STORED' AND po.hash_algorithm = 'SHA-256'
			     AND po.mime_type = 'application/pdf' AND (po.expires_at IS NULL OR po.expires_at > :now)
			WHERE d.opportunity_revision_id = :rev AND d.document_status = 'ACTIVE' AND d.download_status = 'DOWNLOADED'
			  AND d.content_hash = o.content_hash
			ORDER BY CASE d.document_role::text WHEN 'STANDARD_NOTICE' THEN 0 WHEN 'SPECIFICATION_ATTACHMENT' THEN 1 ELSE 2 END,
			         d.original_name, d.id
			""", new MapSqlParameterSource("rev", revision.get()).addValue("now", Timestamp.from(clock.instant())));
		List<Named> files = new ArrayList<>();
		long bytes = 0;
		for (Map<String, Object> row : rows) {
			String name = (String) row.get("original_name");
			StoredDocument document = file(row, noticeVersionId);
			if (document == null || files.size() >= maxFiles || document.byteSize() > maxBytes - bytes) continue;
			bytes += document.byteSize();
			files.add(new Named(document, name));
		}
		return List.copyOf(files);
	}

	/** 파일로 보낼 수 있는 형태(PDF 원본 또는 READY 변환 PDF). 없으면 null. */
	private static StoredDocument file(Map<String, Object> row, UUID noticeVersionId) {
		UUID id = (UUID) row.get("document_id");
		String role = (String) row.get("role");
		if ("application/pdf".equals(row.get("mime_type"))) {
			var key = keyOf((String) row.get("storage_uri"));
			if (key == null || row.get("byte_size") == null) return null;
			return new StoredDocument(id, noticeVersionId, role, key, (String) row.get("object_hash"), ((Number) row.get("byte_size")).longValue(),
				"application/pdf");
		}
		var key = keyOf((String) row.get("pdf_uri"));
		if (key == null || row.get("pdf_size") == null || row.get("pdf_hash") == null) return null;
		return new StoredDocument(id, noticeVersionId, role, key, (String) row.get("pdf_hash"), ((Number) row.get("pdf_size")).longValue(), "application/pdf");
	}

	/** 007 storage_uri → 첨부 영역 키(BE2 NoticeAttachmentStorageLocation.keyOf와 같은 규칙: 영역 접두사를 뗀다). */
	static String keyOf(String uri) {
		return a509.sai42.notice.attachment.NoticeAttachmentStorageLocation.keyOf(uri).orElse(null);
	}
}
