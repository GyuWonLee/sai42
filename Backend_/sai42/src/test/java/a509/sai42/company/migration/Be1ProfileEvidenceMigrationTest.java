package a509.sai42.company.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import a509.sai42.common.idempotency.RequestHasher;

/**
 * V202611081900_01: 056 고정 본문(canonical_text) 기존 행 채우기, 해시 일치 CHECK, 054·056 수정·삭제 거절.
 * V202611102300_01: 기업 정리 함수(소유자 권한)로만 056 내용 칸을 비울 수 있다. 앱 역할의 직접 수정은 거절.
 * 바로 앞 버전까지 올린 DB에 옛 근거를 넣고 나머지를 올려 실제 마이그레이션으로 확인한다.
 */
@Testcontainers
class Be1ProfileEvidenceMigrationTest {

	@Container
	static final PostgreSQLContainer<?> DB = new PostgreSQLContainer<>("postgres:16-alpine");

	private static final UUID COMPANY = UUID.randomUUID();
	private static UUID fromEvidence;
	private static UUID fromRevisionField;
	private static UUID unmatched;
	private static UUID revision;

	@BeforeAll
	static void migrate() throws Exception {
		try (Connection c = connect(); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
		}
		flyway().target(MigrationVersion.fromVersion("202611081800.01")).load().migrate();
		try (Connection c = connect()) {
			UUID user = UUID.randomUUID();
			UUID supplement = UUID.randomUUID();
			update(c, "INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, '1234567890', 'ACTIVE')",
				COMPANY);
			update(c, """
				INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
				                   account_status, email_verified_at)
				VALUES (?, 'sample-582bc0b9@example.invalid', 'sai42.kr', '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
				""", user);
			update(c, """
				INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
				                              supplement_type, verification_status, submitted_at, item_id, item_version,
				                              item_status)
				VALUES (?, ?, ?, 'npsSubscriberCount', '12'::jsonb, '{}'::jsonb, 'DIRECT_INPUT', 'UNVERIFIED', now(), ?, 1,
				        'ACTIVE')
				""", supplement, COMPANY, user, UUID.randomUUID());
			revision = UUID.randomUUID();
			update(c, """
				INSERT INTO company_profile_revisions (id, company_id, revision_no, schema_version, profile_status,
				                                       profile_hash, features_json, frozen_inputs_json,
				                                       generation_policy_version, basis_at, change_reason, data_basis)
				VALUES (?, ?, 1, '1', 'DRAFT', 'hash', '{"schema_version":1,"collection_state":"COMPLETE","items":[]}',
				        '{}', 'v1', now(), 'TEST', 'COMPANY_SHARED')
				""", revision, COMPANY);
			// 이 버전의 프로필 값 field(다른 field가 같은 출처를 쓴 경우를 되찾는 데 쓴다)
			UUID value = UUID.randomUUID();
			update(c, """
				INSERT INTO resolved_profile_values (id, company_id, field_code, value_json, scope_json, resolution_method,
				                                     resolution_policy_version, normalization_version, resolution_reason,
				                                     resolution_status, value_hash, data_basis)
				VALUES (?, ?, 'employeeCount', '12'::jsonb, '{}'::jsonb, 'SINGLE_SOURCE', 'v1', 'v1', '단일 출처',
				        'RESOLVED', 'hash', 'COMPANY_SHARED')
				""", value, COMPANY);
			update(c, """
				INSERT INTO company_profile_revision_values (company_profile_revision_id, resolved_profile_value_id,
				                                             field_code, scope_key, display_order)
				VALUES (?, ?, 'employeeCount', fn_scope_key('{}'::jsonb), 0)
				""", revision, value);
			// 055는 출처마다 한 행이라 처음 field(npsSubscriberCount)로 남는다
			UUID evidence = UUID.randomUUID();
			update(c, """
				INSERT INTO company_evidence (id, company_id, user_supplement_id, evidence_type, title, structured_value_json,
				                              verification_status, content_hash, availability_status)
				VALUES (?, ?, ?, 'WORKFORCE', '인원', jsonb_build_object('field', 'npsSubscriberCount', 'scope', '{}'::jsonb,
				        'value', '12'::jsonb), 'UNVERIFIED', ?, 'AVAILABLE')
				""", evidence, COMPANY, supplement, RequestHasher.sha256("npsSubscriberCount\n{}\n12"));
			UUID otherRevision = insertRevision(c, 2);
			UUID thirdRevision = insertRevision(c, 3);
			fromEvidence = insertRevisionEvidence(c, revision, evidence, RequestHasher.sha256("npsSubscriberCount\n{}\n12"));
			fromRevisionField = insertRevisionEvidence(c, otherRevision, evidence,
				RequestHasher.sha256("employeeCount\n{}\n12"));
			update(c, """
				INSERT INTO company_profile_revision_values (company_profile_revision_id, resolved_profile_value_id,
				                                             field_code, scope_key, display_order)
				VALUES (?, ?, 'employeeCount', fn_scope_key('{}'::jsonb), 0)
				""", otherRevision, value);
			unmatched = insertRevisionEvidence(c, thirdRevision, evidence, "f".repeat(64));
		}
		flyway().load().migrate();
	}

	@Test
	void 기존_근거는_해시에_맞는_문자열로_채우고_되찾지_못하면_비운다() throws Exception {
		try (Connection c = connect()) {
			assertThat(canonical(c, fromEvidence)).isEqualTo("npsSubscriberCount\n{}\n12");
			// 055에 남은 field가 아니라 이번 버전 프로필 값의 field로 되찾는다
			assertThat(canonical(c, fromRevisionField)).isEqualTo("employeeCount\n{}\n12");
			assertThat(canonical(c, unmatched)).isNull();
		}
	}

	@Test
	void 해시와_맞지_않는_문자열은_넣을_수_없다() throws Exception {
		try (Connection c = connect()) {
			UUID evidence = scalar(c, "SELECT company_evidence_id FROM company_profile_revision_evidence WHERE id = ?",
				fromEvidence);
			UUID newRevision = insertRevision(c, 4);
			assertThat(sqlState(c, """
				INSERT INTO company_profile_revision_evidence (id, company_profile_revision_id, company_evidence_id,
				    evidence_role, included_reason, evidence_hash, canonical_text)
				VALUES (?, ?, ?, 'GENERAL', 'TEST', ?, 'employeeCount\n{}\n13')
				""", UUID.randomUUID(), newRevision, evidence, RequestHasher.sha256("employeeCount\n{}\n12")))
				.isEqualTo("23514");
			assertThat(sqlState(c, """
				INSERT INTO company_profile_revision_evidence (id, company_profile_revision_id, company_evidence_id,
				    evidence_role, included_reason, evidence_hash, canonical_text)
				VALUES (?, ?, ?, 'GENERAL', 'TEST', ?, ?)
				""", UUID.randomUUID(), newRevision, evidence, RequestHasher.sha256("employeeCount\n{}\n12"),
				"employeeCount\n{}\n12")).isEqualTo("OK");
		}
	}

	@Test
	void 프로필_근거와_값은_고치거나_지울_수_없다() throws Exception {
		try (Connection c = connect()) {
			assertThat(sqlState(c, "UPDATE company_profile_revision_evidence SET included_reason = 'x' WHERE id = ?",
				fromEvidence)).isEqualTo("23000");
			assertThat(sqlState(c, "DELETE FROM company_profile_revision_evidence WHERE id = ?", fromEvidence))
				.isEqualTo("23000");
			assertThat(sqlState(c, "UPDATE company_profile_revision_values SET display_order = 9 "
				+ "WHERE company_profile_revision_id = ?", revision)).isEqualTo("23000");
			assertThat(sqlState(c, "DELETE FROM company_profile_revision_values WHERE company_profile_revision_id = ?",
				revision)).isEqualTo("23000");
		}
	}

	@Test
	void 기업_정리_함수만_정리_대기_중인_기업의_지난_확정본_근거를_비울_수_있다() throws Exception {
		try (Connection c = connect()) {
			// 다른 테스트가 쓰는 기업(COMPANY) 확정본을 비우지 않게 따로 만든 기업으로 본다
			UUID company = UUID.randomUUID();
			update(c, "INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, '0987654321', 'ACTIVE')",
				company);
			UUID evidence = scalar(c, "SELECT company_evidence_id FROM company_profile_revision_evidence WHERE id = ?",
				fromEvidence);
			String hash = RequestHasher.sha256("npsSubscriberCount\n{}\n12");
			UUID shared = insertRevisionEvidence(c, insertRevision(c, 5, "COMPANY_SHARED", company), evidence, hash);
			UUID publicOnly = insertRevisionEvidence(c, insertRevision(c, 6, "PUBLIC_ONLY", company), evidence, hash);
			UUID keptRevision = insertRevision(c, 7, "PUBLIC_ONLY", company);
			UUID kept = insertRevisionEvidence(c, keptRevision, evidence, hash);
			String purge = "SELECT fn_be1_purge_profile_evidence(?, ARRAY[?]::uuid[])";

			// 정리 대기가 없으면 거절
			assertThat(callState(c, purge, company, keptRevision)).isEqualTo("42501");
			update(c, """
				INSERT INTO company_abandonment_cleanups (id, company_id, last_left_at, cleanup_status)
				VALUES (?, ?, now() - interval '31 days', 'PENDING')
				""", UUID.randomUUID(), company);
			// 연결 회원이 있으면 거절
			UUID member = UUID.randomUUID();
			update(c, """
				INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
				                             joined_at)
				VALUES (?, ?, ?, 'ADMIN', 'CONNECTED', false, now())
				""", member, insertUser(c), company);
			assertThat(callState(c, purge, company, keptRevision)).isEqualTo("42501");
			update(c, "DELETE FROM company_members WHERE id = ?", member);

			// 앱 역할은 UPDATE 권한이 있고 예전 설정값을 넣어도 직접 비울 수 없다(테이블 소유자만, 즉 함수 안에서만)
			update(c, "GRANT SELECT, UPDATE ON company_profile_revision_evidence TO sai42_app");
			c.setAutoCommit(false);
			update(c, "SET LOCAL ROLE sai42_app");
			callState(c, "SELECT set_config('sai42.purge_company_id', ?, true)", company.toString());
			assertThat(sqlState(c, """
				UPDATE company_profile_revision_evidence
				SET canonical_text = NULL, included_reason = 'PURGED', evidence_hash = 'PURGED' WHERE id = ?
				""", shared)).isEqualTo("23000");
			c.rollback();
			c.setAutoCommit(true);
			update(c, "REVOKE SELECT, UPDATE ON company_profile_revision_evidence FROM sai42_app");

			// 함수로는 남길 확정본만 빼고 공개·기업 공유 모두 비운다. 앱 역할도 실행할 수 있다
			c.setAutoCommit(false);
			update(c, "SET LOCAL ROLE sai42_app");
			assertThat(callState(c, purge, company, keptRevision)).isEqualTo("OK");
			c.commit();
			c.setAutoCommit(true);
			String hashOf = "SELECT evidence_hash FROM company_profile_revision_evidence WHERE id = ?";
			assertThat((String)scalar(c, hashOf, shared)).isEqualTo("PURGED");
			assertThat((String)scalar(c, hashOf, publicOnly)).isEqualTo("PURGED");
			assertThat((String)scalar(c, hashOf, kept)).isEqualTo(hash);
			assertThat((String)scalar(c, "SELECT canonical_text FROM company_profile_revision_evidence WHERE id = ?",
				shared)).isNull();
		}
	}

	private static UUID insertUser(Connection c) throws SQLException {
		UUID id = UUID.randomUUID();
		update(c, """
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
			                   account_status, email_verified_at)
			VALUES (?, ?, 'sai42.kr', '회원', '{bcrypt}hash', 'USER', 'ACTIVE', now())
			""", id, "member-" + id + "@sai42.kr");
		return id;
	}

	// SELECT 등 결과가 있는 문장의 SQLSTATE(성공이면 OK)
	private static String callState(Connection c, String sql, Object... args) {
		try (var s = c.prepareStatement(sql)) {
			for (int i = 0; i < args.length; i++) {
				s.setObject(i + 1, args[i]);
			}
			s.execute();
			return "OK";
		} catch (SQLException e) {
			return e.getSQLState();
		}
	}

	private static FluentConfiguration flyway() {
		return Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
			.locations("classpath:db/migration");
	}

	private static UUID insertRevision(Connection c, int revisionNo) throws SQLException {
		return insertRevision(c, revisionNo, "COMPANY_SHARED");
	}

	private static UUID insertRevision(Connection c, int revisionNo, String dataBasis) throws SQLException {
		return insertRevision(c, revisionNo, dataBasis, COMPANY);
	}

	private static UUID insertRevision(Connection c, int revisionNo, String dataBasis, UUID company) throws SQLException {
		UUID id = UUID.randomUUID();
		update(c, """
			INSERT INTO company_profile_revisions (id, company_id, revision_no, schema_version, profile_status,
			                                       profile_hash, features_json, frozen_inputs_json,
			                                       generation_policy_version, basis_at, change_reason, data_basis)
			VALUES (?, ?, ?, '1', 'DRAFT', 'hash', '{"schema_version":1,"collection_state":"COMPLETE","items":[]}',
			        '{}', 'v1', now(), 'TEST', ?)
			""", id, company, revisionNo, dataBasis);
		return id;
	}

	private static UUID insertRevisionEvidence(Connection c, UUID revisionId, UUID evidence, String hash)
		throws SQLException {
		UUID id = UUID.randomUUID();
		update(c, """
			INSERT INTO company_profile_revision_evidence (id, company_profile_revision_id, company_evidence_id,
			                                               evidence_role, included_reason, evidence_hash)
			VALUES (?, ?, ?, 'GENERAL', 'TEST', ?)
			""", id, revisionId, evidence, hash);
		return id;
	}

	private static String canonical(Connection c, UUID id) throws SQLException {
		return scalar(c, "SELECT canonical_text FROM company_profile_revision_evidence WHERE id = ?", id);
	}

	@SuppressWarnings("unchecked")
	private static <T> T scalar(Connection c, String sql, Object... args) throws SQLException {
		try (var s = c.prepareStatement(sql)) {
			for (int i = 0; i < args.length; i++) {
				s.setObject(i + 1, args[i]);
			}
			try (var r = s.executeQuery()) {
				assertThat(r.next()).isTrue();
				return (T)r.getObject(1);
			}
		}
	}

	private static void update(Connection c, String sql, Object... args) throws SQLException {
		try (var s = c.prepareStatement(sql)) {
			for (int i = 0; i < args.length; i++) {
				s.setObject(i + 1, args[i]);
			}
			s.executeUpdate();
		}
	}

	private static String sqlState(Connection c, String sql, Object... args) {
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
