package a509.sai42.user.retention;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 약관에 적은 보유 기간이 지난 기록 파기(145 동의 기록: 탈퇴 후 1년, 141 운영 처리 기록: 1년). 두 표는 추가 전용이라 앱이 직접 지울 수
 * 없고, 기간을 안에 고정한 소유자 함수 fn_be1_purge_expired_retention(V202611121500_01)로만 지운다.
 */
@Repository
class RetentionPurgeRepository {

	private final JdbcTemplate jdbc;

	RetentionPurgeRepository(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 보유 기간이 지난 행을 오래된 것부터 표마다 최대 limit개 지운다. */
	Purged purge(int limit) {
		return jdbc.queryForObject("SELECT consent_events, audit_logs FROM fn_be1_purge_expired_retention(?)",
			(rs, rowNum) -> new Purged(rs.getInt("consent_events"), rs.getInt("audit_logs")), limit);
	}

	/**
	 * @param consentEvents 지운 동의 기록 수(145)
	 * @param auditLogs     지운 운영 처리 기록 수(141)
	 */
	record Purged(int consentEvents, int auditLogs) {
	}
}
