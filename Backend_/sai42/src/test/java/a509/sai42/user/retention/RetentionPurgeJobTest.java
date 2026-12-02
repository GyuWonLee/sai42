package a509.sai42.user.retention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;
import a509.sai42.user.retention.RetentionPurgeRepository.Purged;

/**
 * 보유 기간이 지난 동의 기록(탈퇴 후 1년)·운영 처리 기록(1년)을 매일 지우는 작업. 실제 DB와 파기 함수로 확인한다.
 */
@IntegrationTest
class RetentionPurgeJobTest {

	// 약관 1.0 이용약관(V202611110900_01 고정 ID)
	private static final UUID TERMS = UUID.fromString("a5090000-2026-4111-8000-000000000001");

	@Autowired
	RetentionPurgeRepository purges;

	@Autowired
	RetentionPurgeJob job;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 기본_설정은_켜져_있고_기간이_지난_기록만_지우고_기간_안의_기록은_남긴다() {
		UUID expiredConsent = consent(user("400 days"));
		UUID keptConsent = consent(user("30 days"));
		UUID expiredAudit = audit("400 days");
		UUID keptAudit = audit("30 days");

		Purged purged = job.purgeExpired();

		assertThat(purged.consentEvents()).isGreaterThanOrEqualTo(1);
		assertThat(purged.auditLogs()).isGreaterThanOrEqualTo(1);
		assertThat(exists("user_consent_events", expiredConsent)).isFalse();
		assertThat(exists("user_consent_events", keptConsent)).isTrue();
		assertThat(exists("operator_audit_logs", expiredAudit)).isFalse();
		assertThat(exists("operator_audit_logs", keptAudit)).isTrue();
	}

	@Test
	void 배치보다_많으면_배치_크기씩_반복해_모두_지운다() {
		job.purgeExpired();
		UUID first = audit("401 days"), second = audit("402 days"), third = audit("403 days");

		Purged purged = new RetentionPurgeJob(purges, true, 2).purgeExpired();

		assertThat(purged.auditLogs()).isEqualTo(3);
		assertThat(exists("operator_audit_logs", first)).isFalse();
		assertThat(exists("operator_audit_logs", second)).isFalse();
		assertThat(exists("operator_audit_logs", third)).isFalse();
	}

	@Test
	void 꺼져_있으면_아무것도_지우지_않는다() {
		UUID expiredAudit = audit("400 days");

		assertThat(new RetentionPurgeJob(purges, false, 1000).purgeExpired()).isEqualTo(new Purged(0, 0));

		assertThat(exists("operator_audit_logs", expiredAudit)).isTrue();
		job.purgeExpired();
	}

	@Test
	void 지울_것이_적으면_한_번만_부르고_계속_남으면_반복_상한에서_멈춘다() {
		RetentionPurgeRepository fewer = mock(RetentionPurgeRepository.class);
		when(fewer.purge(anyInt())).thenReturn(new Purged(0, 1));
		new RetentionPurgeJob(fewer, true, 10).purgeExpired();
		verify(fewer, times(1)).purge(10);

		RetentionPurgeRepository endless = mock(RetentionPurgeRepository.class);
		when(endless.purge(anyInt())).thenReturn(new Purged(10, 0));
		assertThat(new RetentionPurgeJob(endless, true, 10).purgeExpired().consentEvents())
			.isEqualTo(10 * RetentionPurgeJob.MAX_ROUNDS);
		verify(endless, times(RetentionPurgeJob.MAX_ROUNDS)).purge(10);
	}

	private UUID user(String withdrawnAgo) {
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
			                   account_status, email_verified_at, withdrawn_at)
			VALUES (?, ?, 'sai42.kr', '탈퇴한 회원', '{bcrypt}unusable', 'USER', 'WITHDRAWN', now(),
			        now() - CAST(? AS interval))
			""", id, "withdrawn-" + id + "@sai42.kr", withdrawnAgo);
		return id;
	}

	private UUID consent(UUID user) {
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO user_consent_events (id, user_id, policy_document_version_id, decision, occurred_at, request_id,
			                                 event_sequence)
			VALUES (?, ?, ?, 'AGREED', now() - interval '2 years', ?, 1)
			""", id, user, TERMS, "req-" + id);
		return id;
	}

	private UUID audit(String ago) {
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO operator_audit_logs (id, operator_user_id, target_type, target_id, action_type, request_id,
			                                 occurred_at)
			VALUES (?, ?, 'TEST', ?, 'TEST_ACTION', 'req', now() - CAST(? AS interval))
			""", id, user("10 days"), UUID.randomUUID(), ago);
		return id;
	}

	private boolean exists(String table, UUID id) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + table + " WHERE id = ?)",
			Boolean.class, id));
	}
}
