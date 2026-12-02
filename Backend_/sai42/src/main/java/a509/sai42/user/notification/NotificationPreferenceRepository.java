package a509.sai42.user.notification;

import java.sql.Time;
import java.time.LocalTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 알림 수신 설정(ERD 146). 사용자당 한 행이고 처음 바꿀 때 만든다. 바꿀 때는 version이 같을 때만 반영한다(조건부 UPDATE·INSERT).
 */
@Repository
class NotificationPreferenceRepository {

	private final NamedParameterJdbcTemplate jdbc;

	NotificationPreferenceRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	Optional<Preferences> find(UUID userId) {
		return jdbc.query("""
			SELECT morning_digest_enabled, deadline_alert_enabled, notice_correction_enabled, morning_send_time,
			       deadline_days_before, version
			FROM user_notification_preferences WHERE user_id = :userId
			""", new MapSqlParameterSource("userId", userId), (rs, rowNum) -> new Preferences(
			rs.getBoolean("morning_digest_enabled"), rs.getBoolean("deadline_alert_enabled"),
			rs.getBoolean("notice_correction_enabled"), rs.getTime("morning_send_time").toLocalTime(),
			rs.getInt("deadline_days_before"), rs.getLong("version"))).stream().findFirst();
	}

	/**
	 * 처음 바꿀 때 행을 만든다(version 1).
	 *
	 * @return 만들었으면 true. 그사이 다른 요청이 먼저 만들었으면 false
	 */
	boolean insert(UUID userId, Preferences values) {
		return jdbc.update("""
			INSERT INTO user_notification_preferences (user_id, morning_digest_enabled, deadline_alert_enabled,
			    notice_correction_enabled, morning_send_time, deadline_days_before, version)
			VALUES (:userId, :morning, :deadline, :correction, :sendTime, :days, 1)
			ON CONFLICT (user_id) DO NOTHING
			""", params(userId, values)) == 1;
	}

	/**
	 * @return version이 같아 바꿨으면 true
	 */
	boolean update(UUID userId, Preferences values, long expectedVersion) {
		return jdbc.update("""
			UPDATE user_notification_preferences
			SET morning_digest_enabled = :morning, deadline_alert_enabled = :deadline,
			    notice_correction_enabled = :correction, morning_send_time = :sendTime,
			    deadline_days_before = :days, version = version + 1
			WHERE user_id = :userId AND version = :version
			""", params(userId, values).addValue("version", expectedVersion)) == 1;
	}

	private static MapSqlParameterSource params(UUID userId, Preferences values) {
		return new MapSqlParameterSource("userId", userId).addValue("morning", values.morningDigestEnabled())
			.addValue("deadline", values.deadlineAlertEnabled()).addValue("correction", values.noticeCorrectionEnabled())
			.addValue("sendTime", Time.valueOf(values.morningSendTime())).addValue("days", values.deadlineDaysBefore());
	}

	/**
	 * @param version 행이 없으면 0
	 */
	record Preferences(boolean morningDigestEnabled, boolean deadlineAlertEnabled, boolean noticeCorrectionEnabled,
					   LocalTime morningSendTime, int deadlineDaysBefore, long version) {

		static final Preferences DEFAULTS = new Preferences(false, false, false, LocalTime.of(9, 0), 3, 0);
	}
}
