package a509.sai42.company.adminchange;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.user.UserDisplayNames;

/**
 * 관리자 변경 재확인 보류(ERD 158 company_admin_change_reviews) 저장. 보류 중인 프로필 항목은 프로필 확정·근거 유효성에서
 * 빠진다({@link #heldItem}).
 */
@Repository
public class AdminChangeReviewRepository {

	static final String PROFILE_ITEM = "PROFILE_ITEM";
	static final String DOCUMENT = "DOCUMENT";

	private final NamedParameterJdbcTemplate jdbc;

	AdminChangeReviewRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 옛 관리자가 올리고 지우지 않은 문서.
	 */
	List<UUID> documentsUploadedBy(UUID companyId, UUID userId) {
		return jdbc.queryForList("""
			SELECT id FROM company_documents
			WHERE company_id = :companyId AND uploaded_by_user_id = :userId AND document_status <> 'DELETED'
			ORDER BY id
			""", params(companyId, userId), UUID.class);
	}

	/**
	 * 최신 버전 작성자가 그 사용자이고 ACTIVE인 항목.
	 */
	List<UUID> itemsAuthoredBy(UUID companyId, UUID userId) {
		return jdbc.queryForList("""
			SELECT s.item_id FROM user_supplements s
			WHERE s.company_id = :companyId AND s.author_user_id = :userId AND s.item_status = 'ACTIVE'
			  AND s.item_version = (SELECT max(l.item_version) FROM user_supplements l
			                        WHERE l.company_id = s.company_id AND l.item_id = s.item_id)
			ORDER BY s.item_id
			""", params(companyId, userId), UUID.class);
	}

	/**
	 * 보류 하나를 만든다. 그 대상이 이미 보류 중이면 그대로 둔다.
	 *
	 * @param parentId 문서에 묶인 항목이면 그 문서 보류 ID
	 * @return 만들었으면 true
	 */
	boolean insertPending(UUID id, UUID companyId, UUID requestId, String targetType, UUID targetId, UUID parentId,
		UUID previousAuthorUserId) {
		return jdbc.update("""
			INSERT INTO company_admin_change_reviews (id, company_id, affiliation_request_id, target_type, target_id,
			    parent_review_id, previous_author_user_id, status)
			VALUES (:id, :companyId, :requestId, :targetType, :targetId, :parentId, :previousAuthor, 'PENDING')
			ON CONFLICT (company_id, target_type, target_id) WHERE status = 'PENDING' DO NOTHING
			""", new MapSqlParameterSource("id", id).addValue("companyId", companyId).addValue("requestId", requestId)
			.addValue("targetType", targetType).addValue("targetId", targetId).addValue("parentId", parentId)
			.addValue("previousAuthor", previousAuthorUserId)) == 1;
	}

	static UUID newId() {
		return IdGenerator.newId();
	}

	/**
	 * 새 관리자가 직접 정할 보류(문서에 묶이지 않은 것) 한 페이지. 생성 순(ID 순).
	 *
	 * @param status  PENDING·KEPT·DELETED
	 * @param afterId 이전 페이지 마지막 보류 ID. 첫 페이지면 null
	 */
	List<ReviewRow> list(UUID companyId, String status, UUID afterId, int limit) {
		return jdbc.query(SELECT + """
			WHERE r.company_id = :companyId AND r.parent_review_id IS NULL AND r.status = :status
			  AND (CAST(:afterId AS uuid) IS NULL OR r.id > :afterId)
			ORDER BY r.id
			LIMIT :limit
			""", new MapSqlParameterSource("companyId", companyId).addValue("status", status)
			.addValue("afterId", afterId).addValue("limit", limit), AdminChangeReviewRepository::row);
	}

	Optional<ReviewRow> find(UUID companyId, UUID reviewId) {
		return jdbc.query(SELECT + " WHERE r.company_id = :companyId AND r.id = :id",
			new MapSqlParameterSource("companyId", companyId).addValue("id", reviewId), AdminChangeReviewRepository::row)
			.stream().findFirst();
	}

	/**
	 * 문서 보류들에 묶인 항목 보류(문서와 함께 보여 주고 함께 정한다). 목록 한 페이지를 한 번에 읽는다.
	 */
	List<ReviewRow> children(UUID companyId, Collection<UUID> parentIds) {
		if (parentIds.isEmpty()) {
			return List.of();
		}
		return jdbc.query(SELECT + """
			WHERE r.company_id = :companyId AND r.parent_review_id IN (:parentIds) ORDER BY r.id
			""", new MapSqlParameterSource("companyId", companyId).addValue("parentIds", parentIds),
			AdminChangeReviewRepository::row);
	}

	/**
	 * 보류 중이고 version이 같을 때만 유지로 정한다. 문서 보류면 묶인 항목 보류도 함께 유지한다.
	 *
	 * @return 정했으면 true(아니면 호출한 쪽이 다시 읽어 409·412를 가린다)
	 */
	boolean keep(UUID companyId, UUID reviewId, long version, UUID decidedBy, Instant now) {
		MapSqlParameterSource params = new MapSqlParameterSource("companyId", companyId).addValue("id", reviewId)
			.addValue("version", version).addValue("decidedBy", decidedBy).addValue("now", Timestamp.from(now));
		boolean kept = jdbc.update("""
			UPDATE company_admin_change_reviews
			SET status = 'KEPT', decided_by_user_id = :decidedBy, decided_at = :now, version = version + 1
			WHERE company_id = :companyId AND id = :id AND status = 'PENDING' AND version = :version
			""", params) == 1;
		if (kept) {
			jdbc.update("""
				UPDATE company_admin_change_reviews
				SET status = 'KEPT', decided_by_user_id = :decidedBy, decided_at = :now, version = version + 1
				WHERE company_id = :companyId AND parent_review_id = :id AND status = 'PENDING'
				""", params);
		}
		return kept;
	}

	// 대상 요약: 항목은 최신 버전의 번호·종류·이름(실적 제목·인증명 등), 문서는 표시 이름·종류. 옛 작성자·정한 사람 이름
	private static final String SELECT = """
		SELECT r.id, r.target_type, r.target_id, r.parent_review_id, r.status, r.decided_at, r.created_at, r.version,
		       %1$s AS previous_author_name, %2$s AS decided_by_name, item.item_version,
		       item.field_code, COALESCE(item.value_json->>'title', item.value_json->>'name') AS item_label,
		       COALESCE(d.display_name, d.original_name) AS document_name, d.document_type
		FROM company_admin_change_reviews r
		JOIN users pa ON pa.id = r.previous_author_user_id
		LEFT JOIN users db ON db.id = r.decided_by_user_id
		LEFT JOIN LATERAL (
		    SELECT s.item_version, s.field_code, s.value_json FROM user_supplements s
		    WHERE r.target_type = 'PROFILE_ITEM' AND s.company_id = r.company_id AND s.item_id = r.target_id
		    ORDER BY s.item_version DESC LIMIT 1
		) item ON TRUE
		LEFT JOIN company_documents d ON r.target_type = 'DOCUMENT' AND d.id = r.target_id
		""".formatted(UserDisplayNames.sql("pa"), "CASE WHEN db.id IS NULL THEN NULL ELSE " + UserDisplayNames.sql("db")
		+ " END");

	private static ReviewRow row(ResultSet rs, int rowNum) throws SQLException {
		Timestamp decidedAt = rs.getTimestamp("decided_at");
		return new ReviewRow(rs.getObject("id", UUID.class), rs.getString("target_type"),
			rs.getObject("target_id", UUID.class), rs.getObject("parent_review_id", UUID.class), rs.getString("status"),
			rs.getString("previous_author_name"), rs.getString("decided_by_name"),
			decidedAt == null ? null : decidedAt.toInstant(), rs.getTimestamp("created_at").toInstant(),
			rs.getLong("version"), rs.getObject("item_version", Long.class), rs.getString("field_code"),
			rs.getString("item_label"), rs.getString("document_name"), rs.getString("document_type"));
	}

	/**
	 * @param itemVersion  항목이면 최신 버전 번호(6.11 삭제에 넘긴다). 문서면 null
	 * @param itemField    항목이면 6.11 항목 종류(field). 문서면 null
	 * @param itemLabel    항목 이름 요약(실적 제목·인증명). 없으면 null
	 * @param documentName 문서면 표시 이름(없으면 원본 이름)
	 */
	record ReviewRow(UUID id, String targetType, UUID targetId, UUID parentReviewId, String status,
					 String previousAuthorName, String decidedByName, Instant decidedAt, Instant createdAt, long version,
					 Long itemVersion, String itemField, String itemLabel, String documentName, String documentType) {
	}

	private static MapSqlParameterSource params(UUID companyId, UUID userId) {
		return new MapSqlParameterSource("companyId", companyId).addValue("userId", userId);
	}

	/**
	 * user_supplements 별칭의 항목이 재확인 보류 중인지 SQL 조건식(프로필 확정·근거 유효성에서 뺄 때 쓴다).
	 * 부분 유일 인덱스(uqx_admin_change_reviews_pending)가 이 조건을 그대로 덮는다.
	 *
	 * @param alias company_id·item_id 칸이 있는 테이블 별칭(예: user_supplements u)
	 */
	public static String heldItem(String alias) {
		return held(PROFILE_ITEM, alias + ".company_id", alias + ".item_id");
	}

	/**
	 * 문서가 재확인 보류 중인지 SQL 조건식(문서 유효기간 조회의 보류 표시에 쓴다).
	 *
	 * @param companyId  기업 ID 칸(예: d.company_id)
	 * @param documentId 문서 ID 칸(예: d.id)
	 */
	public static String heldDocument(String companyId, String documentId) {
		return held(DOCUMENT, companyId, documentId);
	}

	private static String held(String targetType, String companyId, String targetId) {
		return """
			EXISTS (SELECT 1 FROM company_admin_change_reviews held
			        WHERE held.company_id = %s AND held.target_type = '%s'
			          AND held.target_id = %s AND held.status = 'PENDING')""".formatted(companyId, targetType, targetId);
	}
}
