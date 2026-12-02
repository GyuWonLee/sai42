package a509.sai42.company.onboarding;

import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 가입 결과 재구성용 조회(같은 멱등 키 재요청).
 */
@Repository
class CompanyOnboardingRepository {

	private final NamedParameterJdbcTemplate jdbc;

	CompanyOnboardingRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 이 연결이 기업을 새로 시작한 가입인지. 이 연결보다 먼저 생긴 연결이 없거나, 모두 가장 최근에 끝난 기업 정리(ERD 156
	 * DONE) 전에 끝났으면 true다(처음 가입한 기업, 정리가 끝난 기업에 다시 가입). 연결 ID는 시간순이다.
	 */
	boolean startedCompany(UUID companyId, UUID memberId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT NOT EXISTS (
			    SELECT 1 FROM company_members m
			    WHERE m.company_id = :companyId AND m.id < :memberId
			      AND (m.ended_at IS NULL OR m.ended_at > COALESCE((
			          SELECT max(c.completed_at) FROM company_abandonment_cleanups c
			          WHERE c.company_id = :companyId AND c.cleanup_status = 'DONE'), '-infinity'::timestamptz)))
			""", new MapSqlParameterSource("companyId", companyId).addValue("memberId", memberId), Boolean.class));
	}
}
