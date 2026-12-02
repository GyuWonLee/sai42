package a509.sai42.company.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * V202611121500_01: 약관에 적은 보유 기간 파기. 145 동의 기록(탈퇴 후 1년)·141 운영 처리 기록(1년)은 계속 고치거나 지울 수 없고,
 * 소유자 함수 fn_be1_purge_expired_retention 안에서 기간이 지난 행만 지워진다. 앱 역할의 직접 삭제는 거절.
 */
@Testcontainers
class Be1RetentionPurgeMigrationTest {

	@Container
	static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16-alpine");

	// 약관 1.0 이용약관(V202611110900_01 고정 ID)
	private static final UUID TERMS = UUID.fromString("a5090000-2026-4111-8000-000000000001");
	private static final String PURGE = "SELECT consent_events, audit_logs FROM fn_be1_purge_expired_retention(?)";

	@BeforeAll
	static void migrate() throws Exception {
		try (Connection c = connect(); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
		}
		Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
			.locations("classpath:db/migration").load().migrate();
	}

	@Test
	void 동의_기록과_운영_처리_기록은_계속_고칠_수_없고_기간이_안_지난_행은_소유자도_지울_수_없다() throws Exception {
		try (Connection c = connect()) {
			UUID longGone = user(c, "400 days");
			UUID consent = consent(c, longGone);
			UUID recentAudit = audit(c, "10 days");

			assertThat(state(c, "UPDATE user_consent_events SET request_id = 'x' WHERE id = ?", consent)).isEqualTo("23000");
			assertThat(state(c, "UPDATE operator_audit_logs SET reason = 'x' WHERE id = ?", recentAudit)).isEqualTo("23000");
			// 소유자라도 기간 안(1년 미만) 운영 기록과 탈퇴하지 않은 회원의 동의 기록은 지울 수 없다
			assertThat(state(c, "DELETE FROM operator_audit_logs WHERE id = ?", recentAudit)).isEqualTo("23000");
			assertThat(state(c, "DELETE FROM user_consent_events WHERE id = ?", consent(c, user(c, null))))
				.isEqualTo("23000");
		}
	}

	@Test
	void 앱_역할은_기간이_지난_행도_직접_지울_수_없다() throws Exception {
		try (Connection c = connect()) {
			UUID consent = consent(c, user(c, "400 days"));
			UUID oldAudit = audit(c, "400 days");
			update(c, "GRANT SELECT, DELETE ON user_consent_events, operator_audit_logs, users TO sai42_app");
			try {
				c.setAutoCommit(false);
				update(c, "SET LOCAL ROLE sai42_app");
				assertThat(state(c, "DELETE FROM user_consent_events WHERE id = ?", consent)).isEqualTo("23000");
				c.rollback();
				update(c, "SET LOCAL ROLE sai42_app");
				assertThat(state(c, "DELETE FROM operator_audit_logs WHERE id = ?", oldAudit)).isEqualTo("23000");
				c.rollback();
			} finally {
				c.setAutoCommit(true);
				update(c, "REVOKE SELECT, DELETE ON user_consent_events, operator_audit_logs, users FROM sai42_app");
			}
		}
	}

	@Test
	void 파기_함수는_탈퇴_1년이_지난_회원의_동의_기록과_1년이_지난_운영_기록만_오래된_것부터_지운다() throws Exception {
		try (Connection c = connect()) {
			// 다른 테스트가 남긴 기간 지난 행을 먼저 비운다
			purgeAll(c);
			UUID expiredConsent = consent(c, user(c, "400 days"));
			UUID recentlyWithdrawn = consent(c, user(c, "100 days"));
			UUID active = consent(c, user(c, null));
			UUID oldest = audit(c, "500 days");
			UUID older = audit(c, "450 days");
			UUID old = audit(c, "400 days");
			UUID recent = audit(c, "100 days");

			// 앱 역할로 실행(실행 권한만 있음), 표마다 최대 2개
			c.setAutoCommit(false);
			update(c, "SET LOCAL ROLE sai42_app");
			int[] first = purge(c, 2);
			c.commit();
			c.setAutoCommit(true);

			assertThat(first).containsExactly(1, 2);
			assertThat(exists(c, "user_consent_events", expiredConsent)).isFalse();
			assertThat(exists(c, "user_consent_events", recentlyWithdrawn)).isTrue();
			assertThat(exists(c, "user_consent_events", active)).isTrue();
			assertThat(exists(c, "operator_audit_logs", oldest)).isFalse();
			assertThat(exists(c, "operator_audit_logs", older)).isFalse();
			assertThat(exists(c, "operator_audit_logs", old)).as("한 번에 2개까지라 다음 차례").isTrue();

			assertThat(purge(c, 2)).containsExactly(0, 1);
			assertThat(exists(c, "operator_audit_logs", old)).isFalse();
			assertThat(exists(c, "operator_audit_logs", recent)).isTrue();
			assertThat(state(c, PURGE, 0)).isEqualTo("22023");
		}
	}

	private static void purgeAll(Connection c) throws SQLException {
		while (true) {
			int[] purged = purge(c, 1000);
			if (purged[0] == 0 && purged[1] == 0) {
				return;
			}
		}
	}

	private static int[] purge(Connection c, int limit) throws SQLException {
		try (var s = c.prepareStatement(PURGE)) {
			s.setInt(1, limit);
			try (var r = s.executeQuery()) {
				assertThat(r.next()).isTrue();
				return new int[] {r.getInt(1), r.getInt(2)};
			}
		}
	}

	// withdrawnAgo가 null이면 탈퇴하지 않은 회원
	private static UUID user(Connection c, String withdrawnAgo) throws SQLException {
		UUID id = UUID.randomUUID();
		if (withdrawnAgo == null) {
			update(c, """
				INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
				                   account_status, email_verified_at)
				VALUES (?, ?, 'sai42.kr', '회원', '{bcrypt}hash', 'USER', 'ACTIVE', now())
				""", id, "member-" + id + "@sai42.kr");
		} else {
			update(c, """
				INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
				                   account_status, email_verified_at, withdrawn_at)
				VALUES (?, ?, 'sai42.kr', '탈퇴한 회원', '{bcrypt}unusable', 'USER', 'WITHDRAWN', now(),
				        now() - CAST(? AS interval))
				""", id, "withdrawn-" + id + "@sai42.kr", withdrawnAgo);
		}
		return id;
	}

	private static UUID consent(Connection c, UUID user) throws SQLException {
		UUID id = UUID.randomUUID();
		update(c, """
			INSERT INTO user_consent_events (id, user_id, policy_document_version_id, decision, occurred_at, request_id,
			                                 event_sequence)
			VALUES (?, ?, ?, 'AGREED', now() - interval '2 years', ?, 1)
			""", id, user, TERMS, "req-" + id);
		return id;
	}

	private static UUID audit(Connection c, String ago) throws SQLException {
		UUID id = UUID.randomUUID();
		update(c, """
			INSERT INTO operator_audit_logs (id, operator_user_id, target_type, target_id, action_type, request_id,
			                                 occurred_at)
			VALUES (?, ?, 'TEST', ?, 'TEST_ACTION', 'req', now() - CAST(? AS interval))
			""", id, user(c, null), UUID.randomUUID(), ago);
		return id;
	}

	private static boolean exists(Connection c, String table, UUID id) throws SQLException {
		try (var s = c.prepareStatement("SELECT EXISTS (SELECT 1 FROM " + table + " WHERE id = ?)")) {
			s.setObject(1, id);
			try (var r = s.executeQuery()) {
				r.next();
				return r.getBoolean(1);
			}
		}
	}

	private static void update(Connection c, String sql, Object... args) throws SQLException {
		try (var s = c.prepareStatement(sql)) {
			for (int i = 0; i < args.length; i++) {
				s.setObject(i + 1, args[i]);
			}
			s.execute();
		}
	}

	// 문장의 SQLSTATE(성공이면 OK)
	private static String state(Connection c, String sql, Object... args) {
		try {
			update(c, sql, args);
			return "OK";
		} catch (SQLException e) {
			return e.getSQLState();
		}
	}

	private static Connection connect() throws SQLException {
		return DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
	}
}
