package a509.sai42.notice.query;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.notice.query.NoticeHistoryService.FieldChange;

/**
 * 정정 DRAFT 변경 조회 — BE3 내부 포트(READY 3판 3장, BE3 11-06 확정 요구). HTTP로 노출하지 않는다.
 *
 * <ul>
 *   <li>입력: 공고(ANNOUNCEMENT) 또는 신청 단위 id. 단위면 그 단위의 현재 공개 버전과, 그 단위가 따르는 부모 공고의 최신 DRAFT를 비교한다
 *       (단위 버전은 최종화 때만 생기므로 단위 자체의 DRAFT는 없다, A안).</li>
 *   <li>비교: 현재 공개 버전(FINALIZED 최신, 단위면 그 부모 버전) ↔ 그보다 뒤의 최신 DRAFT. 공고명·canonical 항목 차이({@link
 *       NoticeHistoryService#fieldChanges} 같은 규칙)와 006 첨부 추가·삭제·교체(원천 문서 키 기준, 내용 해시로 교체 판단).</li>
 *   <li>첨부 해시가 한쪽이라도 없으면(다운로드 전 등) 교체 여부를 알 수 없으므로 {@code documentsComparable = false}로 "변경 없음"과 구분한다.</li>
 *   <li>DRAFT가 없으면 {@code draftVersionId = null}, 빈 변경. 공개 버전이 없으면 409(상세 API와 같은 기준), 공고가 없으면 404.</li>
 *   <li>BE2는 차이 계산만 한다. 노출 보호·철회 판단은 BE3가 이 조회를 받은 뒤 한다(DRAFT 생성만으로 철회하지 않음).</li>
 * </ul>
 */
@Service
public class NoticeDraftChangeService {

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeHistoryService history;

	public NoticeDraftChangeService(NamedParameterJdbcTemplate jdbc, NoticeHistoryService history) {
		this.jdbc = jdbc;
		this.history = history;
	}

	@Transactional(readOnly = true)
	public DraftChanges draftChanges(UUID noticeId) {
		Objects.requireNonNull(noticeId, "noticeId");
		List<Map<String, Object>> notice = jdbc.queryForList("SELECT unit_type FROM opportunity WHERE id = :id",
			new MapSqlParameterSource("id", noticeId));
		if (notice.isEmpty()) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		List<Map<String, Object>> published = jdbc.queryForList("""
			SELECT r.id, r.revision_no, r.notice_title, r.canonical_payload::text AS canonical,
			       COALESCE(r.parent_opportunity_revision_id, r.id) AS basis_id
			FROM opportunity_revision r
			WHERE r.opportunity_id = :id AND r.revision_status = 'FINALIZED'
			ORDER BY r.revision_no DESC LIMIT 1
			""", new MapSqlParameterSource("id", noticeId));
		if (published.isEmpty()) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "아직 공개된 공고 버전이 없습니다.");
		}
		Map<String, Object> current = published.getFirst();
		UUID publishedId = (UUID) current.get("id");
		UUID basisId = (UUID) current.get("basis_id");
		Map<String, Object> basis = basisId.equals(publishedId) ? current : jdbc.queryForMap("""
			SELECT id, revision_no, notice_title, canonical_payload::text AS canonical FROM opportunity_revision WHERE id = :id
			""", new MapSqlParameterSource("id", basisId));
		List<Map<String, Object>> drafts = jdbc.queryForList("""
			SELECT d.id, d.notice_title, d.canonical_payload::text AS canonical
			FROM opportunity_revision d JOIN opportunity_revision b ON b.id = :basis
			WHERE d.opportunity_id = b.opportunity_id AND d.revision_status = 'DRAFT' AND d.revision_no > b.revision_no
			ORDER BY d.revision_no DESC LIMIT 1
			""", new MapSqlParameterSource("basis", basisId));
		if (drafts.isEmpty()) {
			return new DraftChanges(noticeId, publishedId, basisId, null, List.of(), List.of(), true, Map.of());
		}
		Map<String, Object> draft = drafts.getFirst();
		UUID draftId = (UUID) draft.get("id");
		List<FieldChange> fields = history.fieldChanges((String) basis.get("notice_title"), (String) basis.get("canonical"),
			(String) draft.get("notice_title"), (String) draft.get("canonical"));
		// 바뀐 기관 항목은 값 객체(code·name)도 함께 둔다(BE3 포트 전용, 화면 API는 문자열 그대로)
		Map<String, Object> beforeItems = history.items((String) basis.get("canonical"));
		Map<String, Object> afterItems = history.items((String) draft.get("canonical"));
		Map<String, OrganizationValues> organizations = new LinkedHashMap<>();
		for (FieldChange f : fields) {
			if (f.itemId().startsWith(ORGANIZATION_PREFIX)) {
				organizations.put(f.itemId(), new OrganizationValues(
					NoticeHistoryService.organizationValue(beforeItems.get(f.itemId())),
					NoticeHistoryService.organizationValue(afterItems.get(f.itemId()))));
			}
		}

		Map<String, Doc> before = documents(basisId);
		Map<String, Doc> after = documents(draftId);
		List<DocumentChange> documents = new ArrayList<>();
		boolean comparable = true;
		for (Map.Entry<String, Doc> entry : before.entrySet()) {
			Doc b = entry.getValue();
			Doc a = after.get(entry.getKey());
			if (a == null) {
				documents.add(new DocumentChange("REMOVED", entry.getKey(), b.role(), b.hash(), null));
			} else if (b.hash() == null || a.hash() == null) {
				comparable = false;
			} else if (!b.hash().equals(a.hash())) {
				documents.add(new DocumentChange("REPLACED", entry.getKey(), a.role(), b.hash(), a.hash()));
			}
		}
		for (Map.Entry<String, Doc> entry : after.entrySet()) {
			if (!before.containsKey(entry.getKey())) {
				documents.add(new DocumentChange("ADDED", entry.getKey(), entry.getValue().role(), null,
					entry.getValue().hash()));
			}
		}
		return new DraftChanges(noticeId, publishedId, basisId, draftId, fields, documents, comparable, organizations);
	}

	/** 기관 항목 ID 접두어(canonical {@code organization/역할}). */
	static final String ORGANIZATION_PREFIX = "organization/";

	/** 바뀐 기관 항목의 전후 값 객체 {@code {"code", "name"}}. 값이 없으면 null. */
	public record OrganizationValues(Map<String, Object> before, Map<String, Object> after) {
	}

	private Map<String, Doc> documents(UUID revisionId) {
		Map<String, Doc> docs = new LinkedHashMap<>();
		jdbc.query("""
			SELECT source_document_key, document_role, content_hash FROM document
			WHERE opportunity_revision_id = :rev AND document_status = 'ACTIVE'
			ORDER BY source_document_key
			""", new MapSqlParameterSource("rev", revisionId), rs -> {
			docs.put(rs.getString("source_document_key"), new Doc(rs.getString("document_role"), rs.getString("content_hash")));
		});
		return docs;
	}

	private record Doc(String role, String hash) {
	}

	/**
	 * @param publishedVersionId  비교한 현재 공개 버전(단위면 단위 003)
	 * @param comparedBaseVersionId 실제 비교 기준(단위면 부모 공고 003, 공고면 publishedVersionId와 같음)
	 * @param draftVersionId      비교한 최신 DRAFT(부모 공고 003). 없으면 null
	 * @param documentsComparable 첨부 해시가 없어 교체 여부를 알 수 없는 문서가 있으면 false
	 * @param organizations 바뀐 기관 항목(itemId) → 전후 값 객체. BE3 포트가 기관 값을 객체로 줄 때 쓴다. null이면 빈 값(옛 표본 호환, BE3 리뷰)
	 */
	public record DraftChanges(UUID noticeId, UUID publishedVersionId, UUID comparedBaseVersionId, UUID draftVersionId,
							   List<FieldChange> fields, List<DocumentChange> documents, boolean documentsComparable,
							   Map<String, OrganizationValues> organizations) {

		public DraftChanges {
			fields = List.copyOf(fields);
			documents = List.copyOf(documents);
			organizations = organizations == null ? Map.of() : Map.copyOf(organizations);
		}
	}

	/** @param change ADDED·REMOVED·REPLACED */
	public record DocumentChange(String change, String sourceDocumentKey, String role, String beforeHash,
								 String afterHash) {
	}
}
