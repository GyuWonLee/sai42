package a509.sai42.notice.query;

import java.sql.Timestamp;
import java.time.Instant;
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
import a509.sai42.notice.query.NoticeViews.Detail;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * 공고 차수·버전 목록(NTC-001 {@code GET /notices/{noticeId}/versions}), 정정 전후 내용(NTC-006 {@code /changes}),
 * 공고 첨부 목록(NTC-004 {@code /documents}). API 명세 5.2.
 *
 * <ul>
 *   <li><b>권한·대상</b>: 7.2 상세와 같다({@link NoticeQueryService#get} — ACTIVE 계정, 없는 공고 404, 공개 버전 없음 409).</li>
 *   <li><b>버전</b>: 공개(FINALIZED) 버전만 최신순. DRAFT는 공개 전이라 보이지 않는다.</li>
 *   <li><b>정정 전후</b>: 연속한 두 공개 버전의 정규화 항목(기관·금액·일정·원문 링크)과 제목을 비교해 바뀐 것만 준다. 원문 값을
 *       그대로 주며 해석·판정하지 않는다. 나라장터 변경 이력(058 {@code notice_change_history}) 행이 있으면 함께 준다.</li>
 *   <li><b>첨부</b>: 메타데이터·상태만. 다운로드 서명 URL은 원문 접근(ORG-001)에서만 발급한다. {@code versionId}로 과거 공개 버전의
 *       첨부도 볼 수 있다(그 공고의 공개 버전이 아니면 404).</li>
 * </ul>
 */
@Service
public class NoticeHistoryService {

	private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
	};

	/** 정규화 항목 ID → 화면 표시 이름. 목록에 없는 항목은 ID를 그대로 이름으로 쓴다. */
	static final Map<String, String> LABELS = Map.of(
		"organization/NOTICE_AGENCY", "공고 기관",
		"organization/DEMAND_AGENCY", "수요 기관",
		"amount/ESTIMATED_PRICE", "추정 가격",
		"amount/ALLOCATED_BUDGET", "배정 예산",
		"amount/VAT", "부가가치세",
		"schedule/BID_BEGIN", "입찰서 제출 시작",
		"schedule/BID_CLOSE", "입찰 마감",
		"schedule/OPENING", "개찰",
		"schedule/BID_QUALIFICATION_REGISTRATION", "입찰참가자격 등록 마감",
		"link/NOTICE_DETAIL", "공고 원문 링크");

	private final NoticeQueryService notices;
	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	public NoticeHistoryService(NoticeQueryService notices, NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.notices = notices;
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	// ---- NTC-001 버전 목록 ----

	@Transactional(readOnly = true)
	public List<Version> versions(UUID userId, UUID noticeId) {
		Detail detail = notices.get(userId, noticeId);
		return revisions(noticeId).reversed().stream().map(r -> new Version(r.id(), r.revisionNo(), r.order(), r.title(),
			r.publishedAt(), r.finalizedAt(), r.id().equals(detail.currentVersionId()))).toList();
	}

	// ---- NTC-006 정정 전후 ----

	@Transactional(readOnly = true)
	public List<Change> changes(UUID userId, UUID noticeId) {
		notices.get(userId, noticeId);
		List<Rev> revisions = revisions(noticeId);
		List<Change> changes = new ArrayList<>();
		for (int i = 1; i < revisions.size(); i++) {
			Rev before = revisions.get(i - 1);
			Rev after = revisions.get(i);
			List<FieldChange> fields = fieldChanges(before.title(), before.canonicalPayload(), after.title(),
				after.canonicalPayload());
			changes.add(new Change(before.id(), before.revisionNo(), before.order(), after.id(), after.revisionNo(),
				after.order(), after.finalizedAt(), fields, sourceHistory(after.id())));
		}
		return changes.reversed();
	}

	/** 두 버전의 공고명과 canonical 항목 차이(화면 값 기준). 같으면 빈 목록. 정정 DRAFT 비교(15.x 내부 포트)도 이 규칙을 쓴다. */
	List<FieldChange> fieldChanges(String titleBefore, String canonicalBefore, String titleAfter, String canonicalAfter) {
		List<FieldChange> fields = new ArrayList<>();
		if (!Objects.equals(titleBefore, titleAfter)) {
			fields.add(new FieldChange("title", "공고명", titleBefore, titleAfter));
		}
		Map<String, Object> beforeItems = items(canonicalBefore);
		Map<String, Object> afterItems = items(canonicalAfter);
		LinkedHashMap<String, Boolean> keys = new LinkedHashMap<>();
		beforeItems.keySet().forEach(k -> keys.put(k, true));
		afterItems.keySet().forEach(k -> keys.put(k, true));
		for (String key : keys.keySet()) {
			String b = display(beforeItems.get(key));
			String a = display(afterItems.get(key));
			if (!Objects.equals(b, a)) {
				fields.add(new FieldChange(key, LABELS.getOrDefault(key, key), b, a));
			}
		}
		return fields;
	}

	// ---- NTC-004 첨부 목록 ----

	@Transactional(readOnly = true)
	public List<Document> documents(UUID userId, UUID noticeId, UUID versionId) {
		Detail detail = notices.get(userId, noticeId);
		UUID target = versionId == null ? detail.currentVersionId() : versionId;
		if (revisions(noticeId).stream().noneMatch(r -> r.id().equals(target))) {
			throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
		}
		boolean qualityBlocked = "BLOCKED".equals(jdbc.queryForObject(
			"SELECT overall_status FROM opportunity_revision WHERE id = :rev", new MapSqlParameterSource("rev", target),
			String.class));
		// 이전 버전 첨부: 현재 공개 버전에 같은 파일(내용 해시)이 있으면 그 첨부 id(FE 11-12, 중복 파일 거르기)
		Map<String, UUID> currentByHash = new java.util.HashMap<>();
		if (!target.equals(detail.currentVersionId())) {
			jdbc.query("""
				SELECT d.id, d.content_hash FROM document d
				WHERE d.opportunity_revision_id = :rev AND d.document_status = 'ACTIVE' AND d.download_status = 'DOWNLOADED'
				  AND d.content_hash IS NOT NULL
				ORDER BY CASE d.document_role WHEN 'STANDARD_NOTICE' THEN 0 ELSE 1 END, d.source_document_key, d.id
				""", new MapSqlParameterSource("rev", detail.currentVersionId()),
				rs -> {
					currentByHash.putIfAbsent(rs.getString("content_hash"), rs.getObject("id", UUID.class));
				});
		}
		return jdbc.query("""
			SELECT d.id, d.document_role, d.original_name, d.source_url, d.download_status, d.extraction_status,
			       d.document_status, d.last_download_error_code, o.storage_status, o.mime_type, o.byte_size, d.content_hash
			FROM document d LEFT JOIN stored_object o ON o.id = d.stored_object_id
			WHERE d.opportunity_revision_id = :rev
			ORDER BY CASE d.document_role WHEN 'STANDARD_NOTICE' THEN 0 ELSE 1 END, d.source_document_key, d.id
			""", new MapSqlParameterSource("rev", target), (rs, n) -> {
			String reason = NoticeOriginalAccessService.unavailableReason(rs.getString("document_status"),
				rs.getString("download_status"), rs.getString("storage_status"), qualityBlocked);
			Number size = (Number) rs.getObject("byte_size");
			return new Document(rs.getObject("id", UUID.class), target, rs.getString("document_role"),
				rs.getString("original_name"), NoticeQueryService.originalUrl(rs.getString("source_url")),
				rs.getString("download_status"), rs.getString("extraction_status"), reason == null,
				reason == null ? rs.getString("mime_type") : null, reason == null && size != null ? size.longValue() : null,
				reason, NoticeOriginalAccessService.failureReason(reason, rs.getString("last_download_error_code")),
				"DOWNLOADED".equals(rs.getString("download_status")) && rs.getString("content_hash") != null
					? currentByHash.get(rs.getString("content_hash")) : null);
		});
	}

	// ---- 내부 ----

	/** 공개 버전(오래된 순). */
	private List<Rev> revisions(UUID noticeId) {
		return jdbc.query("""
			SELECT id, revision_no, source_notice_order, notice_title, notice_published_at, finalized_at,
			       canonical_payload::text AS canonical
			FROM opportunity_revision
			WHERE opportunity_id = :id AND revision_status = 'FINALIZED'
			ORDER BY revision_no
			""", new MapSqlParameterSource("id", noticeId), (rs, n) -> new Rev(rs.getObject("id", UUID.class),
			rs.getLong("revision_no"), rs.getString("source_notice_order"), rs.getString("notice_title"),
			instant(rs.getTimestamp("notice_published_at")), instant(rs.getTimestamp("finalized_at")),
			rs.getString("canonical")));
	}

	private List<SourceHistory> sourceHistory(UUID revisionId) {
		return jdbc.query("""
			SELECT changed_item_name, before_value, after_value, changed_at, change_division_name, rebid_no
			FROM notice_change_history WHERE opportunity_revision_id = :rev
			ORDER BY changed_at NULLS LAST, canonical_item_id
			""", new MapSqlParameterSource("rev", revisionId), (rs, n) -> new SourceHistory(rs.getString("changed_item_name"),
			rs.getString("before_value"), rs.getString("after_value"), instant(rs.getTimestamp("changed_at")),
			rs.getString("change_division_name"), rs.getString("rebid_no")));
	}

	/**
	 * 기관 항목의 값 객체 {@code {"code", "name"}}(각 원문, 없으면 null). 기관 항목이 아니거나 값이 없으면 null.
	 * BE3 정정 판정(코드 변경 = 입력 변경, 이름만 변경 = 표시 전용)용(BE3 11-07).
	 */
	@SuppressWarnings("unchecked")
	static Map<String, Object> organizationValue(Object item) {
		if (!(item instanceof Map<?, ?> map) || !(((Map<String, Object>) map).get("value") instanceof Map<?, ?> org)) {
			return null;
		}
		Object code = org.get("code");
		Object name = org.get("name");
		if (code == null && name == null) {
			return null;
		}
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("code", code);
		value.put("name", name);
		return value;
	}

	@SuppressWarnings("unchecked")
	Map<String, Object> items(String canonical) {
		if (canonical == null) {
			return Map.of();
		}
		Map<String, Object> payload = jsonMapper.readValue(canonical, MAP);
		Object items = payload.containsKey("items") ? payload.get("items") : payload;
		return items instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
	}

	/** 항목 값을 화면용 문자열로: 기관은 "이름 (코드)", 그 밖은 원문 값. 값이 없으면 null. */
	@SuppressWarnings("unchecked")
	static String display(Object item) {
		if (!(item instanceof Map<?, ?> map)) {
			return null;
		}
		Object value = ((Map<String, Object>) map).get("value");
		if (value instanceof Map<?, ?> org) {
			Object name = org.get("name");
			Object code = org.get("code");
			if (name == null && code == null) {
				return null;
			}
			return name == null ? String.valueOf(code) : code == null ? String.valueOf(name) : name + " (" + code + ")";
		}
		return value == null ? null : String.valueOf(value);
	}

	private static Instant instant(Timestamp t) {
		return t == null ? null : t.toInstant();
	}

	private record Rev(UUID id, long revisionNo, String order, String title, Instant publishedAt, Instant finalizedAt,
					   String canonicalPayload) {
	}

	/**
	 * @param order   원천 차수 원문(bidNtceOrd)
	 * @param current 7.2 currentVersionId와 같은 버전인지
	 */
	public record Version(UUID versionId, long revisionNo, String order, String title, Instant publishedAt,
						  Instant finalizedAt, boolean current) {
	}

	/** 직전 공개 버전 → 이 버전. fields가 비어 있으면 정규화 항목은 같고 원천 입력만 달라진 버전이다. */
	public record Change(UUID fromVersionId, long fromRevisionNo, String fromOrder, UUID toVersionId, long toRevisionNo,
						 String toOrder, Instant finalizedAt, List<FieldChange> fields, List<SourceHistory> sourceHistory) {
	}

	public record FieldChange(String itemId, String label, String before, String after) {
	}

	/** 나라장터 변경 이력 원문(있을 때만). */
	public record SourceHistory(String changedItemName, String before, String after, Instant changedAt,
								String changeDivisionName, String rebidNo) {
	}

	/**
	 * @param available         내려받을 수 있는지(실제 서명 URL은 원문 접근 API)
	 * @param unavailableReason NOT_DOWNLOADED·DOWNLOAD_FAILED·DELETED·QUALITY_BLOCKED·STORAGE_UNAVAILABLE
	 * @param failureReason     다운로드 실패 원인(URL_MISSING·URL_INVALID·ACCESS_DENIED·NOT_FOUND·DOWNLOAD_ERROR), 없으면 null
	 * @param sameContentAs     이전 버전 첨부일 때, 현재 공개 버전에 내용이 같은 첨부가 있으면 그 첨부 id(내용 해시 비교). 현재 버전 조회·
	 *                          받지 못한 첨부·같은 파일 없음은 null
	 */
	public record Document(UUID documentId, UUID versionId, String role, String originalName, String sourceUrl,
						   String downloadStatus, String extractionStatus, boolean available, String mimeType, Long byteSize,
						   String unavailableReason, String failureReason, UUID sameContentAs) {

		/** sameContentAs 추가 전 호환(FE 11-12). */
		public Document(UUID documentId, UUID versionId, String role, String originalName, String sourceUrl,
						String downloadStatus, String extractionStatus, boolean available, String mimeType, Long byteSize,
						String unavailableReason, String failureReason) {
			this(documentId, versionId, role, originalName, sourceUrl, downloadStatus, extractionStatus, available, mimeType,
				byteSize, unavailableReason, failureReason, null);
		}
	}
}
