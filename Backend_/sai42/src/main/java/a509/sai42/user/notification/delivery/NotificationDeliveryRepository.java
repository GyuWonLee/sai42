package a509.sai42.user.notification.delivery;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.common.entity.IdGenerator;

/**
 * 알림 발송 기록(ERD 147)과 받을 사람(146 설정 + 145 동의) 조회.
 */
@Repository
class NotificationDeliveryRepository {

	private final NamedParameterJdbcTemplate jdbc;

	NotificationDeliveryRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 알림 후보 사용자: 활성 계정, 운영자 아님, 한 종류 이상 켬. 수신 동의(145)는 판단 규칙이 한 곳에만 있도록 호출한 쪽이
	 * {@code PolicyConsentService.emailNotificationConsent}로 확인한다.
	 */
	List<Recipient> findRecipients() {
		return jdbc.query("""
			SELECT u.id, p.morning_digest_enabled, p.deadline_alert_enabled, p.notice_correction_enabled,
			       p.morning_send_time, p.deadline_days_before
			FROM users u
			JOIN user_notification_preferences p ON p.user_id = u.id
			WHERE u.account_status = 'ACTIVE' AND u.service_role = 'USER'
			  AND (p.morning_digest_enabled OR p.deadline_alert_enabled OR p.notice_correction_enabled)
			ORDER BY u.id
			""", new MapSqlParameterSource(), (rs, rowNum) -> new Recipient(rs.getObject("id", UUID.class),
			rs.getBoolean("morning_digest_enabled"), rs.getBoolean("deadline_alert_enabled"),
			rs.getBoolean("notice_correction_enabled"), rs.getObject("morning_send_time", LocalTime.class),
			rs.getInt("deadline_days_before")));
	}

	boolean exists(String deduplicationKey) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM notification_deliveries WHERE deduplication_key = :key)
			""", new MapSqlParameterSource("key", deduplicationKey), Boolean.class));
	}

	/**
	 * 행을 만든다. 같은 키가 이미 있으면 아무것도 하지 않는다.
	 *
	 * @param status 보통 QUEUED. 만들 때 이미 보낼 것이 없으면 CANCELLED(사유는 lastError)로 남겨 같은 날 다시 고르지 않는다
	 * @return 새로 만들었으면 true
	 */
	boolean insert(Queued queued, DeliveryStatus status, String lastError, String payloadJson, Instant scheduledAt) {
		return jdbc.update("""
			INSERT INTO notification_deliveries (id, user_id, company_id, opportunity_id, opportunity_revision_id,
			                                     notification_type, scheduled_at, status, deduplication_key, payload_json,
			                                     last_error)
			VALUES (:id, :userId, :companyId, :opportunityId, :revisionId, :type, :scheduledAt, :status, :key,
			        CAST(:payload AS jsonb), :lastError)
			ON CONFLICT (deduplication_key) DO NOTHING
			""", new MapSqlParameterSource("id", IdGenerator.newId()).addValue("userId", queued.userId())
			.addValue("companyId", queued.companyId()).addValue("opportunityId", queued.opportunityId())
			.addValue("revisionId", queued.revisionId()).addValue("type", queued.type().name())
			.addValue("scheduledAt", Timestamp.from(scheduledAt)).addValue("key", queued.deduplicationKey())
			.addValue("payload", payloadJson).addValue("status", status.name()).addValue("lastError", lastError)) == 1;
	}

	/**
	 * 발송 직전 재확인용 받는 사람 상태(계정·설정). 수신 동의는 {@code PolicyConsentService}로 따로 본다.
	 */
	Optional<RecipientState> findRecipientState(UUID userId) {
		return jdbc.query("""
			SELECT u.email_normalized, u.display_name, u.account_status = 'ACTIVE' AS active,
			       u.service_role = 'OPERATOR' AS operator,
			       COALESCE(p.morning_digest_enabled, false) AS morning_digest_enabled,
			       COALESCE(p.deadline_alert_enabled, false) AS deadline_alert_enabled,
			       COALESCE(p.notice_correction_enabled, false) AS notice_correction_enabled
			FROM users u
			LEFT JOIN user_notification_preferences p ON p.user_id = u.id
			WHERE u.id = :userId
			""", new MapSqlParameterSource("userId", userId), (rs, rowNum) -> new RecipientState(
			rs.getString("email_normalized"), rs.getString("display_name"), rs.getBoolean("active"),
			rs.getBoolean("operator"), rs.getBoolean("morning_digest_enabled"), rs.getBoolean("deadline_alert_enabled"),
			rs.getBoolean("notice_correction_enabled"))).stream().findFirst();
	}

	Optional<String> companyName(UUID companyId) {
		return jdbc.query("SELECT company_name_cache FROM companies WHERE id = :id",
			new MapSqlParameterSource("id", companyId), (rs, rowNum) -> rs.getString(1)).stream()
			.filter(name -> name != null && !name.isBlank()).findFirst();
	}

	/**
	 * 보낼 때가 된 대기 행을 사용자·종류 묶음 단위로 가져간다. 발송 중으로 바꾸고 선점 표시를 남기며 시도 수를 올린다.
	 *
	 * @param groupLimit         한 번에 가져가는 묶음 수(행 수가 아님)
	 * @param includeCorrections 정정 알림 시간 밖이면 false: 정정 행은 가져가지 않고(시도 수도 쓰지 않음) 다음 허용 시각까지 둔다
	 */
	List<Claimed> claimDue(Instant now, UUID leaseToken, Instant leaseUntil, int groupLimit, boolean includeCorrections) {
		// 한 통으로 묶는 단위(사용자·종류)로 가져간다: 묶음을 먼저 고르고 그 묶음의 보낼 행을 모두 함께 선점한다.
		// 서버 여러 대가 같은 묶음을 나눠 갖지 않도록 묶음마다 트랜잭션 잠금을 걸고, 다른 서버가 잡은 묶음은 이번에 건너뛴다.
		// 잠금 키는 두 칸(테이블, 묶음)이라 한 칸 키를 쓰는 다른 잠금과 겹치지 않는다
		return jdbc.query("""
			WITH candidate AS (
			    SELECT user_id, notification_type
			    FROM notification_deliveries
			    WHERE status = 'QUEUED' AND scheduled_at <= :now AND (next_retry_at IS NULL OR next_retry_at <= :now)
			      AND (:includeCorrections OR notification_type <> 'NOTICE_CORRECTION')
			    GROUP BY user_id, notification_type
			    ORDER BY min(scheduled_at), user_id, notification_type
			    LIMIT :limit
			), locked AS (
			    SELECT user_id, notification_type FROM candidate
			    WHERE pg_try_advisory_xact_lock(hashtext('notification_deliveries'),
			                                    hashtext(user_id::text || ':' || notification_type))
			), due AS (
			    SELECT d.id FROM notification_deliveries d
			    JOIN locked l ON l.user_id = d.user_id AND l.notification_type = d.notification_type
			    WHERE d.status = 'QUEUED' AND d.scheduled_at <= :now AND (d.next_retry_at IS NULL OR d.next_retry_at <= :now)
			    FOR UPDATE OF d SKIP LOCKED
			)
			UPDATE notification_deliveries d
			SET status = 'SENDING', lease_token = :token, lease_expires_at = :leaseUntil,
			    attempt_count = d.attempt_count + 1
			FROM due
			WHERE d.id = due.id
			RETURNING d.id, d.user_id, d.company_id, d.opportunity_id, d.opportunity_revision_id, d.notification_type,
			          d.payload_json::text AS payload, d.attempt_count
			""", new MapSqlParameterSource("now", Timestamp.from(now)).addValue("token", leaseToken)
			.addValue("leaseUntil", Timestamp.from(leaseUntil)).addValue("limit", groupLimit)
			.addValue("includeCorrections", includeCorrections),
			(rs, rowNum) -> new Claimed(rs.getObject("id", UUID.class), rs.getObject("user_id", UUID.class),
				rs.getObject("company_id", UUID.class), rs.getObject("opportunity_id", UUID.class),
				rs.getObject("opportunity_revision_id", UUID.class),
				NotificationType.valueOf(rs.getString("notification_type")), rs.getString("payload"),
				rs.getInt("attempt_count")));
	}

	void markSent(Collection<UUID> ids, UUID leaseToken, Instant sentAt, String providerMessageId) {
		release(ids, leaseToken, DeliveryStatus.SENT, null, Timestamp.from(sentAt), providerMessageId, null);
	}

	/**
	 * 보내지 않고 대기로 되돌린다. 선점 때 올린 시도 수를 되돌려 시도를 쓰지 않은 것으로 한다(예: 정정 알림 시간이 지남).
	 */
	void deferWithoutAttempt(Collection<UUID> ids, UUID leaseToken, String reason) {
		jdbc.update("""
			UPDATE notification_deliveries
			SET status = 'QUEUED', lease_token = NULL, lease_expires_at = NULL, last_error = :reason,
			    attempt_count = GREATEST(attempt_count - 1, 0), next_retry_at = NULL
			WHERE id = ANY(CAST(:ids AS uuid[])) AND lease_token = :token AND status = 'SENDING'
			""", new MapSqlParameterSource("ids", ids.toArray(UUID[]::new)).addValue("token", leaseToken)
			.addValue("reason", reason));
	}

	/** 보내지 않은 실패: 재시도 시각 뒤 다시 가져간다 */
	void requeue(Collection<UUID> ids, UUID leaseToken, String error, Instant retryAt) {
		release(ids, leaseToken, DeliveryStatus.QUEUED, error, null, null, Timestamp.from(retryAt));
	}

	/**
	 * @param status FAILED·CANCELLED·UNKNOWN
	 */
	void finish(Collection<UUID> ids, UUID leaseToken, DeliveryStatus status, String reason) {
		release(ids, leaseToken, status, reason, null, null, null);
	}

	// 이 선점 표시를 가진 발송 중 행만 바꾼다(선점이 끝나 다른 처리로 넘어간 행은 건드리지 않음)
	private void release(Collection<UUID> ids, UUID leaseToken, DeliveryStatus status, String lastError,
		Timestamp sentAt, String providerMessageId, Timestamp nextRetryAt) {
		jdbc.update("""
			UPDATE notification_deliveries
			SET status = :status, lease_token = NULL, lease_expires_at = NULL, last_error = :lastError, sent_at = :sentAt,
			    provider_message_id = :messageId, next_retry_at = :nextRetryAt
			WHERE id = ANY(CAST(:ids AS uuid[])) AND lease_token = :token AND status = 'SENDING'
			""", new MapSqlParameterSource("ids", ids.toArray(UUID[]::new)).addValue("token", leaseToken)
			.addValue("status", status.name()).addValue("lastError", lastError).addValue("sentAt", sentAt)
			.addValue("messageId", providerMessageId).addValue("nextRetryAt", nextRetryAt));
	}

	/**
	 * 선점 시간이 지난 발송 중 행은 보냈는지 알 수 없으므로 UNKNOWN으로 둔다(다시 보내지 않음).
	 *
	 * @return 바꾼 행 수
	 */
	int markExpiredSendingUnknown(Instant now) {
		return jdbc.update("""
			UPDATE notification_deliveries
			SET status = 'UNKNOWN', lease_token = NULL, lease_expires_at = NULL, last_error = 'LEASE_EXPIRED'
			WHERE status = 'SENDING' AND lease_expires_at < :now
			""", new MapSqlParameterSource("now", Timestamp.from(now)));
	}

	/**
	 * 끝난 행(SENT·CANCELLED·FAILED) 중 기준 시각보다 오래된 것을 지운다. UNKNOWN은 운영 확인용으로 남긴다.
	 *
	 * @return 지운 행 수
	 */
	int purgeFinishedBefore(Instant before) {
		return jdbc.update("""
			DELETE FROM notification_deliveries
			WHERE status IN ('SENT', 'CANCELLED', 'FAILED') AND updated_at < :before
			""", new MapSqlParameterSource("before", Timestamp.from(before)));
	}

	record Recipient(UUID userId, boolean morningDigest, boolean deadlineAlert, boolean noticeCorrection,
					 LocalTime morningSendTime, int deadlineDaysBefore) {
	}

	record RecipientState(String email, String displayName, boolean active, boolean operator, boolean morningDigest,
						  boolean deadlineAlert, boolean noticeCorrection) {

		boolean enabled(NotificationType type) {
			return switch (type) {
				case MORNING_DIGEST -> morningDigest;
				case DEADLINE_ALERT -> deadlineAlert;
				case NOTICE_CORRECTION -> noticeCorrection;
			};
		}
	}

	record Claimed(UUID id, UUID userId, UUID companyId, UUID opportunityId, UUID revisionId, NotificationType type,
				   String payloadJson, int attemptCount) {
	}

	/**
	 * @param companyId     알림을 만든 기업(현재 연결 기업)
	 * @param opportunityId 대상 공고(아침 요약은 없음)
	 * @param revisionId    대상 공고 버전(정정·마감은 만들 때의 현재 버전)
	 */
	record Queued(UUID userId, UUID companyId, UUID opportunityId, UUID revisionId, NotificationType type,
				  String deduplicationKey) {
	}
}
