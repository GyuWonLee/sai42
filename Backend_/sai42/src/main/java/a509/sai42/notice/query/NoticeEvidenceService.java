package a509.sai42.notice.query;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.query.NoticeViews.Detail;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 근거 공개 조회(API 3.12 「공고 근거 공개 조회 계약」) — 공고의 현재 공개 버전(7.2와 같은 규칙)에 속한 근거(009 evidence_span)를
 * 공개 상태와 함께 돌려준다. AI 대화({@code NoticeChatQueryService})가 근거를 인용할 때 이 메서드를 쓴다.
 *
 * <ul>
 *   <li>공고·버전: {@link NoticeQueryService#get}과 같다(ACTIVE 계정, ANNOUNCEMENT, 최신 FINALIZED, 없으면 404·FINALIZED 없으면 409).
 *       다른 버전의 근거는 넣지 않는다(버전 일치).</li>
 *   <li>공개 상태(BE2 매핑, 009 저장값과 별개):
 *     <ul>
 *       <li>{@code AVAILABLE} — 근거 AVAILABLE, 문서 ACTIVE, 저장 파일이 있으면 STORED, 공고 overall이 BLOCKED가 아님</li>
 *       <li>{@code DELETED} — 근거 SOURCE_DELETED이고 저장 파일 파기(007 DELETED)가 확인됨</li>
 *       <li>{@code BLOCKED} — 그 밖의 모든 경우(SOURCE_DELETED지만 파기 미확인, 문서 DELETED, 파일 삭제 대기·실패, 공고 품질 BLOCKED)</li>
 *     </ul>
 *     SOURCE_DELETED만으로 실제 파기를 단정하지 않는다. NOT_FOUND는 근거 ID로 묻는 일괄 조회에서 쓰며, 공고 단위 조회에는 없다.</li>
 *   <li><b>AVAILABLE이 아니면 인용문·페이지·offset·위치·내용 해시·파일명을 넣지 않는다</b>(null). 근거 ID·문서 ID·역할·상태만 준다.</li>
 *   <li>공고 overall(READY 등)을 함께 준다. FINALIZED는 READY가 아니므로, 소비자는 검토 전 자료를 확정 정보처럼 표시하지 않는다.</li>
 *   <li>조회 실패는 예외로 전달한다(빈 목록·DELETED로 바꾸지 않음).</li>
 * </ul>
 */
@Service
public class NoticeEvidenceService {

	public static final int MAX_ITEMS = 80;

	private final NoticeQueryService notices;
	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	public NoticeEvidenceService(NoticeQueryService notices, NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.notices = notices;
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	@Transactional(readOnly = true)
	@SuppressWarnings("unchecked")
	public PublicEvidence publicEvidence(UUID userId, UUID noticeId) {
        return readEvidence(userId, noticeId, false);
    }

    /** Chat-only full current parse corpus. The public 3.12 response keeps its existing 80 item cap. */
    @Transactional(readOnly = true)
    public PublicEvidence chatEvidence(UUID userId, UUID noticeId) {
        return readEvidence(userId, noticeId, true);
    }

    private PublicEvidence readEvidence(UUID userId, UUID noticeId, boolean chat) {
		Objects.requireNonNull(noticeId, "noticeId");
		Detail detail = notices.get(userId, noticeId);
		UUID versionId = detail.currentVersionId();
		String overall = jdbc.queryForObject("SELECT overall_status FROM opportunity_revision WHERE id = :rev",
			new MapSqlParameterSource("rev", versionId), String.class);
		boolean qualityBlocked = "BLOCKED".equals(overall);
		List<EvidenceItem> items = jdbc.query("""
			SELECT e.id, e.document_id, d.document_role, e.availability_status, d.document_status,
			       o.storage_status, e.quote_text, e.page_no, e.start_offset, e.end_offset,
			       e.location_json::text AS location, e.content_hash, d.original_name
			FROM evidence_span e
			JOIN document d ON d.id = e.document_id
			LEFT JOIN stored_object o ON o.id = d.stored_object_id
			WHERE d.opportunity_revision_id = :rev
              AND (:chat = false OR NOT EXISTS (SELECT 1 FROM notice_document_current_parse cp WHERE cp.document_id=d.id)
                   OR EXISTS (SELECT 1 FROM notice_document_current_parse cp JOIN notice_parse_block pb ON pb.parse_result_id=cp.parse_result_id
                              WHERE cp.document_id=d.id AND pb.evidence_span_id=e.id))
			ORDER BY d.document_role, d.source_document_key,
              CASE WHEN :chat THEN (SELECT COALESCE(pb.source_order,pb.block_index) FROM notice_document_current_parse cp
                JOIN notice_parse_block pb ON pb.parse_result_id=cp.parse_result_id WHERE cp.document_id=d.id AND pb.evidence_span_id=e.id) END NULLS LAST,
              e.page_no NULLS LAST, e.start_offset NULLS LAST, e.id
			LIMIT :limit
			""", new MapSqlParameterSource("rev", versionId).addValue("limit", chat ? 20001 : MAX_ITEMS).addValue("chat",chat), (rs, i) -> {
			Status status = status(rs.getString("availability_status"), rs.getString("document_status"),
				rs.getString("storage_status"), qualityBlocked);
			UUID evidenceId = rs.getObject("id", UUID.class);
			UUID documentId = rs.getObject("document_id", UUID.class);
			String role = rs.getString("document_role");
			if (status != Status.AVAILABLE) {
				return new EvidenceItem(evidenceId, documentId, role, status, null, null, null, null, null, null, null);
			}
			return new EvidenceItem(evidenceId, documentId, role, status, rs.getString("quote_text"),
				(Integer) rs.getObject("page_no"), (Integer) rs.getObject("start_offset"), (Integer) rs.getObject("end_offset"),
				jsonMapper.readValue(rs.getString("location"), Map.class), rs.getString("content_hash"),
				rs.getString("original_name"));
		});
		if(chat && items.size()>20000)throw new a509.sai42.common.exception.BusinessException(a509.sai42.common.exception.CommonErrorCode.VALIDATION_ERROR);
        return new PublicEvidence(noticeId, versionId, overall, items);
	}

	static Status status(String availability, String documentStatus, String storageStatus, boolean qualityBlocked) {
		if ("SOURCE_DELETED".equals(availability)) {
			return "DELETED".equals(storageStatus) ? Status.DELETED : Status.BLOCKED;
		}
		boolean fileUsable = storageStatus == null || "STORED".equals(storageStatus);
		if ("AVAILABLE".equals(availability) && "ACTIVE".equals(documentStatus) && fileUsable && !qualityBlocked) {
			return Status.AVAILABLE;
		}
		return Status.BLOCKED;
	}

	/** 3.12 공개 조회 상태(공고 단위 조회에서는 NOT_FOUND 없음). */
	public enum Status {
		AVAILABLE, BLOCKED, DELETED
	}

	/**
	 * @param noticeVersionId 근거가 속한 공개 버전(7.2 currentVersionId)
	 * @param overallStatus   그 버전의 품질 overall. READY가 아니면 검토 전 자료다
	 */
	public record PublicEvidence(UUID noticeId, UUID noticeVersionId, String overallStatus, List<EvidenceItem> items) {

		public PublicEvidence {
			items = List.copyOf(items);
		}
	}

	/**
	 * AVAILABLE이 아니면 {@code quoteText}부터 {@code originalName}까지 모두 null이다.
	 *
	 * @param documentRole 006 역할(STANDARD_NOTICE·SPECIFICATION_ATTACHMENT)
	 */
	public record EvidenceItem(UUID evidenceId, UUID documentId, String documentRole, Status status, String quoteText,
							   Integer pageNo, Integer startOffset, Integer endOffset, Map<String, Object> location,
							   String contentHash, String originalName) {
	}
}
