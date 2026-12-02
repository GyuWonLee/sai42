package a509.sai42.company.affiliation.operator;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.company.affiliation.operator.OperatorSummaryService.CompanyItem;
import a509.sai42.company.affiliation.operator.OperatorSummaryService.Summary;
import a509.sai42.company.affiliation.operator.OperatorSummaryService.VerificationStatus;

/**
 * 운영자 요약·가입 회사 목록 조회(OPS 요약, ERD 001·126·140). 기업 단위 숫자만 읽고 회원 개인정보는 읽지 않는다.
 */
@Repository
class OperatorSummaryRepository {

	// 연결 회원(회원·관리자, 연결됨, 소속 종료 안 됨, 계정 활성): ConnectedMembers와 같은 기준으로 센다
	private static final String CONNECTED = """
		m.company_role IN ('MEMBER', 'ADMIN') AND m.connection_status = 'CONNECTED' AND m.ended_at IS NULL
		AND u.account_status = 'ACTIVE'""";

	private final NamedParameterJdbcTemplate jdbc;

	OperatorSummaryRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	Summary summary(UUID operatorId) {
		return jdbc.queryForObject("""
			SELECT count(*) FILTER (WHERE status = 'DOCUMENTS_REQUIRED') AS documents_required,
			       count(*) FILTER (WHERE status = 'OPERATOR_REVIEW_PENDING') AS review_pending,
			       count(*) FILTER (WHERE status = 'RESUBMISSION_REQUIRED') AS resubmission_required,
			       count(*) FILTER (WHERE status = 'OPERATOR_REVIEW_PENDING'
			                        AND assigned_operator_id = :operator) AS assigned_to_me,
			       count(*) FILTER (WHERE status = 'OPERATOR_REVIEW_PENDING'
			                        AND assigned_operator_id IS NULL) AS unassigned,
			       count(*) FILTER (WHERE disposal_status = 'FAILED') AS disposal_failed
			FROM company_affiliation_requests
			""", new MapSqlParameterSource("operator", operatorId), (rs, rowNum) -> new Summary(
			rs.getLong("documents_required"), rs.getLong("review_pending"), rs.getLong("resubmission_required"),
			rs.getLong("assigned_to_me"), rs.getLong("unassigned"), rs.getLong("disposal_failed")));
	}

	/**
	 * 최근 가입(이번 연결 시작일 역순, 같으면 ID 역순)부터. 정리가 끝난 기업에 다시 가입하면 확인 시각(verified_at)이 새로
	 * 찍혀 그날이 가입일이다. 확인 시각이 없는 행(앱 밖에서 넣은 행)은 기업 행이 생긴 날을 쓴다.
	 *
	 * @param before   이전 페이지 마지막 기업의 위치. 첫 페이지면 null
	 * @param brnDigits 사업자번호 검색(숫자만). 없으면 null
	 * @param name     기업명 일부 검색. 없으면 null
	 */
	List<CompanyItem> companies(Position before, String brnDigits, String name, int limit) {
		return jdbc.query("""
			SELECT c.id, c.business_registration_no, c.company_name_cache, c.joined_at,
			       counts.member_count, counts.candidate_count, counts.admin_count,
			       (SELECT count(*) FROM company_affiliation_requests r
			        WHERE r.company_id = c.id
			          AND r.status IN ('DOCUMENTS_REQUIRED', 'OPERATOR_REVIEW_PENDING', 'RESUBMISSION_REQUIRED'))
			           AS open_verification_count
			FROM (SELECT companies.*, COALESCE(verified_at, created_at) AS joined_at FROM companies) c
			CROSS JOIN LATERAL (
			    SELECT count(*) FILTER (WHERE %s) AS member_count,
			           count(*) FILTER (WHERE %s AND m.company_role = 'ADMIN') AS admin_count,
			           count(*) FILTER (WHERE m.company_role = 'ADMIN_CANDIDATE' AND m.ended_at IS NULL
			                            AND u.account_status = 'ACTIVE') AS candidate_count
			    FROM company_members m JOIN users u ON u.id = m.user_id
			    WHERE m.company_id = c.id
			) counts
			WHERE (CAST(:beforeAt AS timestamptz) IS NULL OR (c.joined_at, c.id) < (:beforeAt, :beforeId))
			  AND (CAST(:brn AS text) IS NULL OR c.business_registration_no LIKE '%%' || :brn || '%%')
			  AND (CAST(:name AS text) IS NULL OR c.company_name_cache ILIKE '%%' || :name || '%%')
			ORDER BY c.joined_at DESC, c.id DESC
			LIMIT :limit
			""".formatted(CONNECTED, CONNECTED), new MapSqlParameterSource()
			.addValue("beforeAt", before == null ? null : Timestamp.from(before.joinedAt()))
			.addValue("beforeId", before == null ? null : before.companyId())
			.addValue("brn", brnDigits).addValue("name", name).addValue("limit", limit), (rs, rowNum) -> {
			long admins = rs.getLong("admin_count");
			long candidates = rs.getLong("candidate_count");
			long members = rs.getLong("member_count");
			VerificationStatus status = admins > 0 ? VerificationStatus.ADMIN_CONFIRMED
				: candidates > 0 ? VerificationStatus.CANDIDATE_ONLY
				: members > 0 ? VerificationStatus.NO_ADMIN : VerificationStatus.NO_MEMBER;
			return new CompanyItem(rs.getObject("id", UUID.class), rs.getString("business_registration_no"),
				rs.getString("company_name_cache"), rs.getTimestamp("joined_at").toInstant(),
				members, candidates, status, rs.getLong("open_verification_count"));
		});
	}

	/**
	 * @param joinedAt  이번 연결 시작일(가입일)
	 */
	record Position(Instant joinedAt, UUID companyId) {
	}
}
