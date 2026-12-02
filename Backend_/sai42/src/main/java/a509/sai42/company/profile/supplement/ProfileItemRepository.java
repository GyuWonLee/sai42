package a509.sai42.company.profile.supplement;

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

import a509.sai42.company.adminchange.AdminChangeReviewRepository;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.user.UserDisplayNames;

/**
 * 직접 보완 항목(ERD 050 user_supplements) 저장·조회. 수정·삭제도 같은 item_id에 버전을 올린 새 행이다(기존 행은 바꾸지 않음).
 */
@Repository
class ProfileItemRepository {

	private final NamedParameterJdbcTemplate jdbc;

	ProfileItemRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * jsonb 정규 문자열. 공공 관측 value_json::text와 그대로 비교할 수 있게 DB에서 정규화한다.
	 */
	String canonicalJson(String json) {
		return jdbc.queryForObject("SELECT CAST(:json AS jsonb)::text", new MapSqlParameterSource("json", json),
			String.class);
	}

	/**
	 * 같은 기업·항목·범위의 공공 관측 값(회원이 충돌을 확인할 때 본 값). 다른 기업·항목·범위 관측이거나 없으면 empty.
	 */
	Optional<String> observationValue(UUID companyId, UUID observationId, String field, String scopeJson) {
		return jdbc.queryForList("""
			SELECT value_json::text FROM source_observations
			WHERE id = :id AND company_id = :companyId AND field_code = :field
			  AND scope_key = fn_scope_key(CAST(:scope AS jsonb))
			""", new MapSqlParameterSource().addValue("id", observationId).addValue("companyId", companyId)
			.addValue("field", field).addValue("scope", scopeJson), String.class).stream().findFirst();
	}

	void insert(NewRow row) {
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, supersedes_ref, item_id, item_version, item_status,
			    conflict_acknowledged_observation_id, company_document_value_review_id)
			VALUES (:id, :companyId, :authorId, :field, CAST(:value AS jsonb), CAST(:scope AS jsonb), :type,
			        'UNVERIFIED', :submittedAt, :supersedes, :itemId, :version, :status, :acknowledged, :reviewId)
			""", new MapSqlParameterSource().addValue("id", row.id()).addValue("companyId", row.companyId())
			.addValue("type", row.reviewId() == null ? "DIRECT_INPUT" : "DOCUMENT_REVIEW")
			.addValue("reviewId", row.reviewId())
			.addValue("authorId", row.authorId()).addValue("field", row.field()).addValue("value", row.valueJson())
			.addValue("scope", row.scopeJson()).addValue("submittedAt", Timestamp.from(row.submittedAt()))
			.addValue("supersedes", row.supersedes()).addValue("itemId", row.itemId())
			.addValue("version", row.version()).addValue("status", row.status())
			.addValue("acknowledged", row.acknowledgedObservationId()));
	}

	/**
	 * 행 하나와 입력자 이름(탈퇴 회원은 "탈퇴한 회원", 117 조회와 같은 문구).
	 */
	Optional<StoredRow> find(UUID companyId, UUID rowId) {
		List<StoredRow> rows = jdbc.query("""
			SELECT s.id, s.item_id, s.item_version, s.item_status, s.field_code, s.scope_json::text AS scope_json,
			       s.value_json::text AS value_json, s.author_user_id, s.submitted_at,
			       %s AS author_name
			FROM user_supplements s JOIN users u ON u.id = s.author_user_id
			WHERE s.id = :id AND s.company_id = :companyId
			""".formatted(UserDisplayNames.sql("u")), new MapSqlParameterSource().addValue("id", rowId).addValue("companyId", companyId)
			,
			(rs, rowNum) -> new StoredRow(rs.getObject("id", UUID.class), rs.getObject("item_id", UUID.class),
				rs.getLong("item_version"), rs.getString("item_status"), rs.getString("field_code"),
				rs.getString("scope_json"), rs.getString("value_json"), rs.getObject("author_user_id", UUID.class),
				rs.getString("author_name"), rs.getTimestamp("submitted_at").toInstant()));
		return rows.stream().findFirst();
	}

	/**
	 * 이 문서의 값 확인(079 → 078 → 077 → 문서)으로 만든 항목 중 최신 버전이 아직 그 확인값이고 ACTIVE인 것. 회원이 6.11로
	 * 고쳤으면(최신이 직접 입력) 빠진다.
	 */
	List<DocumentRow> findLatestFromDocument(UUID companyId, UUID documentId) {
		return findDocumentItems(companyId, List.of(documentId)).stream().filter(item -> !item.edited())
			.map(DocumentItemRow::row).toList();
	}

	/**
	 * 문서별로, 그 문서의 값 확인으로 시작한 항목의 최신 행을 한 문장으로 읽는다(자료함·삭제 영향이 같은 시점을 보게).
	 * <ul>
	 *   <li>edited false: 최신 버전이 아직 그 문서 확인값이고 ACTIVE(문서를 지우면 함께 빠짐)</li>
	 *   <li>edited true: 회원이 6.11로 고쳐 최신이 직접 입력이고 ACTIVE(문서를 지워도 남음)</li>
	 * </ul>
	 * 두 경우는 겹치지 않는다. 최신이 삭제·다른 출처면 결과에 없다. 문서에서 시작한 항목만 먼저 고른 뒤 항목마다 최신 행을 본다
	 * (기업 전체 보완값을 훑지 않게).
	 */
	List<DocumentItemRow> findDocumentItems(UUID companyId, Collection<UUID> documentIds) {
		if (documentIds.isEmpty()) {
			return List.of();
		}
		return jdbc.query("""
			WITH from_document AS (
			    SELECT DISTINCT x.company_document_id AS document_id, s.item_id
			    FROM company_document_extraction_runs x
			    JOIN company_document_extracted_values v ON v.company_document_extraction_run_id = x.id
			    JOIN company_document_value_reviews r ON r.company_document_extracted_value_id = v.id
			    JOIN user_supplements s ON s.company_document_value_review_id = r.id
			    WHERE x.company_document_id IN (:documentIds) AND s.company_id = :companyId
			)
			SELECT f.document_id, latest.id, latest.item_id, latest.item_version, latest.field_code,
			       latest.value_json::text AS value_json, latest.scope_json::text AS scope_json, latest.author_user_id,
			       latest.supplement_type = 'DIRECT_INPUT' AS edited
			FROM from_document f
			JOIN LATERAL (
			    SELECT l.id, l.item_id, l.item_version, l.item_status, l.field_code, l.value_json, l.scope_json,
			           l.author_user_id, l.supplement_type, l.submitted_at, l.company_document_value_review_id
			    FROM user_supplements l
			    WHERE l.company_id = :companyId AND l.item_id = f.item_id
			    ORDER BY l.item_version DESC LIMIT 1
			) latest ON TRUE
			WHERE latest.item_status = 'ACTIVE'
			  AND (latest.supplement_type = 'DIRECT_INPUT' OR EXISTS (
			      SELECT 1 FROM company_document_value_reviews r
			      JOIN company_document_extracted_values v ON v.id = r.company_document_extracted_value_id
			      JOIN company_document_extraction_runs x ON x.id = v.company_document_extraction_run_id
			      WHERE r.id = latest.company_document_value_review_id AND x.company_document_id = f.document_id))
			ORDER BY latest.submitted_at, latest.item_id
			""", new MapSqlParameterSource("companyId", companyId).addValue("documentIds", documentIds),
			(rs, rowNum) -> new DocumentItemRow(rs.getObject("document_id", UUID.class), documentRow(rs),
				rs.getBoolean("edited")));
	}

	/**
	 * 기업의 모든 항목 중 최신 버전이 ACTIVE인 것(마지막 회원이 떠난 기업 정리). 행 모양은 문서 확인 항목과 같다.
	 */
	List<DocumentRow> findLatestActive(UUID companyId) {
		return jdbc.query("""
			SELECT s.id, s.item_id, s.item_version, s.field_code, s.value_json::text AS value_json,
			       s.scope_json::text AS scope_json, s.author_user_id
			FROM user_supplements s
			WHERE s.company_id = :companyId AND s.item_status = 'ACTIVE'
			  AND s.item_version = (SELECT max(l.item_version) FROM user_supplements l
			                        WHERE l.company_id = s.company_id AND l.item_id = s.item_id)
			ORDER BY s.submitted_at, s.item_id
			""", new MapSqlParameterSource("companyId", companyId), (rs, rowNum) -> documentRow(rs));
	}

	private static DocumentRow documentRow(ResultSet rs) throws SQLException {
		return new DocumentRow(rs.getObject("id", UUID.class), rs.getObject("item_id", UUID.class),
			rs.getLong("item_version"), rs.getString("field_code"), rs.getString("value_json"),
			rs.getString("scope_json"), rs.getObject("author_user_id", UUID.class));
	}

	/**
	 * 항목(item_id)의 최신 버전 행. 없으면 empty(다른 기업 항목도 empty).
	 */
	Optional<StoredRow> findLatest(UUID companyId, UUID itemId) {
		return jdbc.queryForList("""
			SELECT id FROM user_supplements WHERE company_id = :companyId AND item_id = :itemId
			ORDER BY item_version DESC LIMIT 1
			""", new MapSqlParameterSource().addValue("companyId", companyId).addValue("itemId", itemId), UUID.class)
			.stream().findFirst().flatMap(rowId -> find(companyId, rowId));
	}

	/**
	 * 여러 문서의 확인 인증 값(`notice` 모듈 보관 자료 제안). 이 기업의 삭제되지 않은 문서마다, 그 문서 확인(079 → 078 → 077)으로 만든
	 * 인증 항목 중 최신 버전이 ACTIVE인 것의 값. 항목이 없는 문서도 한 행(항목 칸 null)으로 나온다. 항목 순서는 항목 ID(생성 순).
	 * 최신 버전이 직접 입력이면 확인 뒤 회원이 고친 값이다. 관리자 변경 재확인 보류 중인 항목은 값에서 빼고(ACC-010 즉시 제외), 문서마다
	 * 보류 여부(review_pending)를 함께 준다.
	 */
	List<CertificationRow> findCertificationsFromDocuments(UUID companyId, Collection<UUID> documentIds) {
		return jdbc.query("""
			WITH items AS (
			    SELECT DISTINCT d.company_id, d.id AS document_id, s.item_id
			    FROM company_documents d
			    LEFT JOIN company_document_extraction_runs x ON x.company_document_id = d.id
			    LEFT JOIN company_document_extracted_values v ON v.company_document_extraction_run_id = x.id
			    LEFT JOIN company_document_value_reviews r ON r.company_document_extracted_value_id = v.id
			    LEFT JOIN user_supplements s ON s.company_document_value_review_id = r.id
			        AND s.company_id = :companyId AND s.field_code = :field
			    WHERE d.company_id = :companyId AND d.id IN (:documentIds) AND d.document_status <> 'DELETED'
			), pending AS (
			    SELECT DISTINCT i.document_id FROM items i WHERE %1$s OR %2$s
			)
			SELECT i.document_id, latest.item_id, latest.supplement_type, latest.scope_json->>'certType' AS cert_type,
			       latest.value_json->>'name' AS name, latest.value_json->>'validFrom' AS valid_from,
			       latest.value_json->>'validUntil' AS valid_until, latest.value_json->>'holderName' AS holder_name,
			       latest.value_json->>'noExpiry' = 'true' AS no_expiry,
			       p.document_id IS NOT NULL AS review_pending
			FROM items i
			LEFT JOIN pending p ON p.document_id = i.document_id
			LEFT JOIN LATERAL (
			    SELECT l.item_id, l.item_status, l.supplement_type, l.scope_json, l.value_json FROM user_supplements l
			    WHERE l.company_id = :companyId AND l.item_id = i.item_id
			    ORDER BY l.item_version DESC LIMIT 1
			) latest ON latest.item_status = :active AND NOT %2$s
			ORDER BY i.document_id, latest.item_id
			""".formatted(AdminChangeReviewRepository.heldDocument("i.company_id", "i.document_id"),
				AdminChangeReviewRepository.heldItem("i")),
			new MapSqlParameterSource("companyId", companyId).addValue("documentIds", documentIds)
			.addValue("field", ProfileFields.CERTIFICATIONS).addValue("active", ProfileItemService.ACTIVE),
			(rs, rowNum) -> new CertificationRow(rs.getObject("document_id", UUID.class),
				rs.getObject("item_id", UUID.class), "DIRECT_INPUT".equals(rs.getString("supplement_type")),
				rs.getString("cert_type"), rs.getString("name"), rs.getString("valid_from"),
				rs.getString("valid_until"), rs.getBoolean("no_expiry"), rs.getString("holder_name"),
				rs.getBoolean("review_pending")));
	}

	/**
	 * @param itemId        인증 항목이 없으면 null(나머지 항목 칸도 null). 관리자 변경 재확인 보류 중인 항목도 null
	 * @param edited        최신 버전이 직접 입력(확인 뒤 회원이 고침)
	 * @param noExpiry      무기한 인증(값 noExpiry가 true)
	 * @param reviewPending 문서나 그 문서에서 확인된 항목이 관리자 변경 재확인 보류 중(문서마다 같은 값)
	 */
	record CertificationRow(UUID documentId, UUID itemId, boolean edited, String certType, String name,
							String validFrom, String validUntil, boolean noExpiry, String holderName,
							boolean reviewPending) {
	}

	/**
	 * 문서 확인으로 만든 항목의 최신 행.
	 *
	 * @param rowId 최신 버전 행 ID(삭제 버전이 대체한다)
	 */
	record DocumentRow(UUID rowId, UUID itemId, long itemVersion, String field, String valueJson, String scopeJson,
					   UUID authorId) {
	}

	/**
	 * @param documentId 이 항목이 시작된 문서
	 * @param row        항목의 최신 행
	 * @param edited     회원이 고쳐 최신이 직접 입력이면 true(문서를 지워도 남음), 아직 문서 확인값이면 false
	 */
	record DocumentItemRow(UUID documentId, DocumentRow row, boolean edited) {
	}

	/**
	 * @param supersedes 수정·삭제가 대체하는 이전 행. 처음 입력이면 null
	 * @param status     ACTIVE 또는 DELETED
	 * @param reviewId   문서 값 확인 기록(079). 있으면 DOCUMENT_REVIEW, 없으면 직접 입력(DIRECT_INPUT)
	 */
	record NewRow(UUID id, UUID companyId, UUID authorId, String field, String valueJson, String scopeJson,
				  Instant submittedAt, UUID supersedes, UUID itemId, long version, String status,
				  UUID acknowledgedObservationId, UUID reviewId) {

		// 직접 입력·수정·삭제
		NewRow(UUID id, UUID companyId, UUID authorId, String field, String valueJson, String scopeJson,
			Instant submittedAt, UUID supersedes, UUID itemId, long version, String status,
			UUID acknowledgedObservationId) {
			this(id, companyId, authorId, field, valueJson, scopeJson, submittedAt, supersedes, itemId, version, status,
				acknowledgedObservationId, null);
		}
	}

	record StoredRow(UUID id, UUID itemId, long version, String status, String field, String scopeJson,
					 String valueJson, UUID authorId, String authorName, Instant submittedAt) {
	}
}
