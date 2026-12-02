package a509.sai42.company.affiliation.operator;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.ConnectionStatus;
import a509.sai42.user.UserDisplayNames;

/**
 * 운영자 소속 확인·관리자 이의제기 조회·배정(ERD 126, API 6.17 OPS-001·6.18). 목록은 먼저 온 요청부터(ID 순).
 */
@Repository
class OperatorAffiliationRepository {

	// 목록·상세가 함께 읽는 칸(row()와 짝)
	private static final String SELECT_ROW = """
		SELECT r.id, r.company_id, c.company_name_cache, c.business_registration_no, u.display_name,
		       u.email_normalized, r.request_type, r.method, r.status, r.auto_result_reason, r.created_at,
		       r.submitted_at, r.reviewed_at, r.closed_at, r.close_reason, r.rejection_reason,
		       r.assigned_operator_id, r.disposal_status, r.submitted_documents_json::text AS documents
		FROM company_affiliation_requests r
		JOIN companies c ON c.id = r.company_id
		JOIN users u ON u.id = r.requester_user_id""";

	private static final String OPEN = "('DOCUMENTS_REQUIRED', 'OPERATOR_REVIEW_PENDING', 'RESUBMISSION_REQUIRED')";

	private final NamedParameterJdbcTemplate jdbc;

	OperatorAffiliationRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @param status         요청 상태. 없으면 null(전체)
	 * @param requestType    종류(AFFILIATION·ADMIN_CLAIM). 없으면 null(전체)
	 * @param disposalStatus 제출 서류 파기 상태. 없으면 null(전체)
	 * @param companyId      한 기업의 신청 이력만 볼 때. 주면 최근순(ID 역순, UUID v7이라 생성순), 없으면 null(먼저 온 순)
	 * @param afterId        이전 페이지 마지막 요청 ID. 첫 페이지면 null
	 */
	List<Row> list(String status, String requestType, String disposalStatus, UUID companyId, UUID afterId,
		int limit) {
		boolean latestFirst = companyId != null;
		return jdbc.query("""
			%s
			WHERE (CAST(:status AS text) IS NULL OR r.status = :status)
			  AND (CAST(:type AS text) IS NULL OR r.request_type = :type)
			  AND (CAST(:disposal AS text) IS NULL OR r.disposal_status = :disposal)
			  AND (CAST(:companyId AS uuid) IS NULL OR r.company_id = :companyId)
			  AND (CAST(:afterId AS uuid) IS NULL OR r.id %s :afterId)
			ORDER BY r.id %s
			LIMIT :limit
			""".formatted(SELECT_ROW, latestFirst ? "<" : ">", latestFirst ? "DESC" : "ASC"),
			new MapSqlParameterSource().addValue("status", status).addValue("type", requestType)
			.addValue("disposal", disposalStatus).addValue("companyId", companyId).addValue("afterId", afterId)
			.addValue("limit", limit),
			OperatorAffiliationRepository::row);
	}

	/**
	 * 관리자 이의제기 검토 정보: 다툼 대상 관리자, 지금 관리자, 신청자의 지금 연결. 탈퇴 회원은 이름 대신 "탈퇴한 회원"이고
	 * 이메일은 주지 않는다.
	 */
	ClaimContext claimContext(UUID requestId) {
		return jdbc.queryForObject("""
			SELECT %1$s AS previous_name,
			       CASE WHEN pu.account_status = 'WITHDRAWN' THEN NULL ELSE pu.email_normalized END AS previous_email,
			       admin.user_id AS current_user_id, %2$s AS current_name,
			       CASE WHEN cu.account_status = 'WITHDRAWN' THEN NULL ELSE cu.email_normalized END AS current_email,
			       r.previous_admin_user_id, m.company_id AS member_company_id, m.company_role, m.connection_status
			FROM company_affiliation_requests r
			LEFT JOIN users pu ON pu.id = r.previous_admin_user_id
			LEFT JOIN company_members admin ON admin.company_id = r.company_id AND admin.company_role = 'ADMIN'
			     AND admin.ended_at IS NULL
			LEFT JOIN users cu ON cu.id = admin.user_id
			LEFT JOIN company_members m ON m.user_id = r.requester_user_id AND m.ended_at IS NULL
			WHERE r.id = :id
			""".formatted(UserDisplayNames.sql("pu"), UserDisplayNames.sql("cu")),
			new MapSqlParameterSource("id", requestId), (rs, rowNum) -> new ClaimContext(rs.getString("previous_name"),
				rs.getString("previous_email"), rs.getObject("previous_admin_user_id", UUID.class),
				rs.getObject("current_user_id", UUID.class), rs.getString("current_name"),
				rs.getString("current_email"), rs.getObject("member_company_id", UUID.class),
				enumOrNull(CompanyRole.class, rs.getString("company_role")),
				enumOrNull(ConnectionStatus.class, rs.getString("connection_status"))));
	}

	Optional<Row> find(UUID requestId) {
		return jdbc.query("""
			%s
			WHERE r.id = :id
			""".formatted(SELECT_ROW), new MapSqlParameterSource("id", requestId), OperatorAffiliationRepository::row)
			.stream().findFirst();
	}

	/**
	 * 진행 중이고 맡은 운영자가 없으면 이 운영자에게 배정한다(한 문장이라 동시에 열어도 한 명만). version을 올린다.
	 *
	 * @return 배정했으면 true
	 */
	boolean assignIfUnassigned(UUID requestId, UUID operatorId) {
		return jdbc.update("""
			UPDATE company_affiliation_requests
			SET assigned_operator_id = :operator, version = version + 1
			WHERE id = :id AND assigned_operator_id IS NULL AND status IN %s
			""".formatted(OPEN), new MapSqlParameterSource("id", requestId).addValue("operator", operatorId)) == 1;
	}

	/**
	 * 제출 서류 파일(076). 저장됨이 아니면 볼 수 없다.
	 */
	Optional<StoredFile> storedFile(UUID fileId) {
		return jdbc.query("""
			SELECT storage_uri, file_format FROM company_file_objects
			WHERE id = :id AND storage_status = 'STORED'
			""", new MapSqlParameterSource("id", fileId),
			(rs, rowNum) -> new StoredFile(rs.getString("storage_uri"), rs.getString("file_format")))
			.stream().findFirst();
	}

	private static Row row(ResultSet rs, int rowNum) throws SQLException {
		return new Row(rs.getObject("id", UUID.class), rs.getObject("company_id", UUID.class),
			rs.getString("company_name_cache"), rs.getString("business_registration_no"),
			rs.getString("display_name"), rs.getString("email_normalized"), rs.getString("request_type"),
			rs.getString("method"), rs.getString("status"), rs.getString("auto_result_reason"),
			instant(rs, "created_at"), instant(rs, "submitted_at"), instant(rs, "reviewed_at"),
			instant(rs, "closed_at"), rs.getString("close_reason"), rs.getString("rejection_reason"),
			rs.getObject("assigned_operator_id", UUID.class), rs.getString("disposal_status"),
			rs.getString("documents"));
	}

	private static <E extends Enum<E>> E enumOrNull(Class<E> type, String value) {
		return value == null ? null : Enum.valueOf(type, value);
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		Timestamp value = rs.getTimestamp(column);
		return value == null ? null : value.toInstant();
	}

	record Row(UUID id, UUID companyId, String companyName, String businessRegistrationNo, String requesterName,
			   String requesterEmail, String requestType, String method, String status, String autoResultReason,
			   Instant createdAt, Instant submittedAt, Instant reviewedAt, Instant closedAt, String closeReason,
			   String rejectionReason, UUID assignedOperatorId, String disposalStatus, String documentsJson) {
	}

	record StoredFile(String storageUri, String format) {
	}

	/**
	 * @param currentUserId   지금 관리자. 없으면 null(이름·이메일도 null)
	 * @param memberCompanyId 신청자의 활성 연결 기업. 연결이 없으면 null(역할·상태도 null)
	 */
	record ClaimContext(String previousName, String previousEmail, UUID previousUserId, UUID currentUserId,
						String currentName, String currentEmail, UUID memberCompanyId, CompanyRole memberRole,
						ConnectionStatus memberConnectionStatus) {

		// 지금 관리자가 다툼 대상 관리자와 같은지(아니면 그사이 관리자가 바뀜)
		boolean sameAdmin() {
			return previousUserId.equals(currentUserId);
		}
	}
}
