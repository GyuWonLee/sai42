package a509.sai42.company.profile.workplace;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.user.UserDisplayNames;

/**
 * 국민연금 사업장 후보(ERD 048, candidate_type NPS_WORKPLACE) 조회·확인 기록.
 */
@Repository
class WorkplaceCandidateRepository {

	static final String CANDIDATE_TYPE = "NPS_WORKPLACE";

	private final NamedParameterJdbcTemplate jdbc;

	WorkplaceCandidateRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 기업의 국민연금 후보. 사업장마다 최신 후보 1건(자료 월 최신 → 만든 시각 최신)이다. 후보는 다음 달 자료마다 새로 쌓이지만
	 * (가입 확인 판정의 월별 근거) 화면에는 사업장별 최신만 보인다. 자료 월 최신순, 같은 월이면 이름순.
	 *
	 * @param candidateId 하나만 읽으려면 그 후보 ID, 전체면 null
	 */
	List<Row> find(UUID companyId, UUID candidateId) {
		return jdbc.query("""
			WITH latest AS (
			    SELECT DISTINCT ON (candidate_business_key) *
			    FROM company_match_candidates
			    WHERE company_id = :companyId AND candidate_type = :type
			      AND (CAST(:candidateId AS uuid) IS NULL OR id = :candidateId)
			    ORDER BY candidate_business_key, candidate_identifiers_json ->> 'dataMonth' DESC, created_at DESC, id DESC
			)
			SELECT c.id, c.candidate_name, c.candidate_identifiers_json ->> 'seq' AS seq,
			       c.candidate_identifiers_json ->> 'dataMonth' AS data_month,
			       c.candidate_identifiers_json ->> 'regionCode' AS region_code, c.review_status, c.reviewed_by_ref,
			       c.reviewed_at,
			       %s AS reviewer_name
			FROM latest c
			LEFT JOIN users u ON u.id = c.reviewed_by_user_id
			ORDER BY c.candidate_identifiers_json ->> 'dataMonth' DESC, c.candidate_name, c.id
			""".formatted(UserDisplayNames.sql("u")), new MapSqlParameterSource().addValue("companyId", companyId).addValue("candidateId", candidateId)
			.addValue("type", CANDIDATE_TYPE),
			(rs, rowNum) -> {
				Timestamp reviewedAt = rs.getTimestamp("reviewed_at");
				return new Row(rs.getObject("id", UUID.class), rs.getString("candidate_name"), rs.getString("seq"), rs.getString("data_month"),
					rs.getString("region_code"), rs.getString("review_status"), rs.getString("reviewed_by_ref"),
					rs.getString("reviewer_name"), reviewedAt == null ? null : reviewedAt.toInstant());
			});
	}

	/**
	 * 회원 확인 결과를 기록한다(검토자 표시 user + 회원 ID + 시각). 다시 바꾸면 덮어쓴다.
	 */
	void review(UUID candidateId, String status, UUID userId, String reason, Instant now) {
		jdbc.update("""
			UPDATE company_match_candidates
			SET review_status = :status, reviewed_by_ref = 'user', reviewed_by_user_id = :userId, reviewed_at = :now,
			    decision_reason = :reason, updated_at = :now
			WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", candidateId).addValue("status", status)
			.addValue("userId", userId).addValue("reason", reason).addValue("now", Timestamp.from(now)));
	}

	/**
	 * 한 기업에 승인 사업장은 하나다. 새로 승인한 것 말고 승인돼 있던 후보(자동 승인 포함)를 거절로 바꾼다.
	 *
	 * @return 거절로 바꾼 후보
	 */
	List<Row> approvedOthers(UUID companyId, UUID candidateId) {
		return find(companyId, null).stream()
			.filter(row -> "APPROVED".equals(row.reviewStatus()) && !row.id().equals(candidateId)).toList();
	}

	/**
	 * @param seq           국민연금 사업장 번호
	 * @param dataMonth     자료 월(yyyyMM)
	 * @param reviewedByRef 검토자 표시(user 또는 system:{정책})
	 * @param reviewerName  확인한 회원 이름(탈퇴 회원은 "탈퇴한 회원"). 자동 확인이거나 확인 전이면 null
	 */
	record Row(UUID id, String name, String seq, String dataMonth, String regionCode,
			   String reviewStatus, String reviewedByRef, String reviewerName, Instant reviewedAt) {
	}
}
