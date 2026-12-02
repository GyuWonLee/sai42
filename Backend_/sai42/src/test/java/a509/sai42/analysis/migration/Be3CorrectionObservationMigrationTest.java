package a509.sai42.analysis.migration;

import static org.assertj.core.api.Assertions.*;

import java.sql.*;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * V202611072400_03 정정 DRAFT 관측: 공용 도메인 값, 136의 OBSERVED(작업 없음) 형태, 관측 진입점의 멱등·거절, 앱 역할 비공개와
 * 런타임 설정기 권한을 실제 마이그레이션에서 검증한다.
 */
@Testcontainers
class Be3CorrectionObservationMigrationTest {
	@Container static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");
	static final String CALL = "SELECT sp_be3_observe_correction_draft(?,?,?,?,?,?,?::jsonb,?::jsonb)";

	@BeforeAll static void migrate() throws Exception {
		try (var c = connect(); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
			s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO sai42_app");
			s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT EXECUTE ON FUNCTIONS TO sai42_app");
		}
		var flyway = Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
			.locations("classpath:db/migration").load();
		flyway.migrate();
		flyway.validate();
	}
	static Connection connect() throws SQLException { return DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()); }
	static Object scalar(Connection c, String sql, Object... args) throws SQLException {
		try (var s = c.prepareStatement(sql)) {
			for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
			try (var r = s.executeQuery()) { assertThat(r.next()).isTrue(); return r.getObject(1); }
		}
	}
	static String sqlState(Connection c, String sql, Object... args) {
		try (var s = c.prepareStatement(sql)) { for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]); s.execute(); return "OK"; }
		catch (SQLException e) { return e.getSQLState(); }
	}

	@Test void observationIsRecordedOnceWithoutAJobAndReplaysOnlyForTheSameRequest() throws Exception {
		try (var c = connect()) {
			UUID dispatch = UUID.randomUUID(), notice = UUID.randomUUID();
			String payload = "{\"trigger\":\"NOTICE_CORRECTION_DRAFTED\",\"n\":1}";
			assertThat(scalar(c, CALL, dispatch, "BE2", "COMPANY_SHARED", notice, "MODIFIED", 2L, payload, "[]")).isEqualTo("OBSERVED");
			assertThat(scalar(c, """
				SELECT analysis_job_id IS NULL AND disposition='OBSERVED' AND trigger_type='NOTICE_CORRECTION_DRAFTED' AND company_id IS NULL
				FROM analysis_job_dispatches WHERE dispatch_request_id=?""", dispatch)).isEqualTo(true);
			// 같은 요청 재전달은 같은 응답, 다른 본문은 거절
			assertThat(scalar(c, CALL, dispatch, "BE2", "COMPANY_SHARED", notice, "MODIFIED", 2L, payload, "[]")).isEqualTo("OBSERVED");
			assertThat(sqlState(c, CALL, dispatch, "BE2", "COMPANY_SHARED", notice, "MODIFIED", 2L, "{\"n\":2}", "[]")).isEqualTo("23514");
			assertThat(scalar(c, "SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id=?", dispatch)).isEqualTo(1L);
			assertThat(scalar(c, "SELECT count(*) FROM analysis_jobs")).isEqualTo(0L);
		}
	}

	@Test void invalidRequestsAndNonPublishedTargetsAreRejectedWithoutPartialWrites() throws Exception {
		try (var c = connect()) {
			UUID notice = UUID.randomUUID();
			assertThat(sqlState(c, CALL, UUID.randomUUID(), "BE1", "PUBLIC_ONLY", notice, "MODIFIED", 1L, "{}", "[]")).isEqualTo("22023");
			assertThat(sqlState(c, CALL, UUID.randomUUID(), "BE2", "PUBLIC_ONLY", notice, "ADDED", 1L, "{}", "[]")).isEqualTo("22023");
			UUID dispatch = UUID.randomUUID();
			String target = "[{\"id\":\"" + UUID.randomUUID() + "\",\"analysisId\":\"" + UUID.randomUUID()
				+ "\",\"publishedVersionId\":\"" + UUID.randomUUID() + "\",\"impact\":\"DISPLAY_ONLY\",\"reason\":\"DISPLAY_ONLY\",\"inputChanges\":[]}]";
			assertThat(sqlState(c, CALL, dispatch, "BE2", "PUBLIC_ONLY", notice, "MODIFIED", 1L, "{}", target)).isEqualTo("23514");
			// 같은 TX의 136 기록도 함께 되돌아간다
			assertThat(scalar(c, "SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id=?", dispatch)).isEqualTo(0L);
		}
	}

	@Test void jobsNeverCarryTheObservationTriggerAndOtherDispositionsStillNeedAJob() throws Exception {
		try (var c = connect()) {
			assertThat(sqlState(c, """
				INSERT INTO analysis_jobs (id, data_basis, trigger_type, change_type, application_context_json, application_context_hash,
				    rules_version, requested_at, source_notice_version_no)
				VALUES (?, 'PUBLIC_ONLY', 'NOTICE_CORRECTION_DRAFTED', 'MODIFIED', fn_be3_normalize_application_context('{}'::jsonb),
				    fn_be3_application_context_hash('{}'::jsonb), 'task-fit-v1', now(), 1)""", UUID.randomUUID())).isEqualTo("23514");
			assertThat(sqlState(c, """
				INSERT INTO analysis_job_dispatches (dispatch_request_id, analysis_job_id, producer, disposition, data_basis, trigger_type,
				    change_type, request_payload_json, received_at)
				VALUES (?, NULL, 'BE2', 'CREATED', 'PUBLIC_ONLY', 'NOTICE_VERSION_CREATED', 'ADDED', '{}'::jsonb, now())""",
				UUID.randomUUID())).isEqualTo("23514");
			assertThat(scalar(c, "SELECT 'OBSERVED'::d_dispatch_disposition::text")).isEqualTo("OBSERVED");
		}
	}

	@Test void observationObjectsStayClosedToTheAppRoleAndOpenOnlyThroughTheConfigurator() throws Exception {
		try (var c = connect(); var s = c.createStatement()) {
			String sp = "public.sp_be3_observe_correction_draft(uuid,text,text,uuid,text,bigint,jsonb,jsonb)";
			assertThat(scalar(c, "SELECT has_function_privilege('sai42_app',?,'EXECUTE')", sp)).isEqualTo(false);
			assertThat(scalar(c, "SELECT has_table_privilege('sai42_app','public.analysis_correction_observations','SELECT')")).isEqualTo(false);
			s.execute("CREATE ROLE c03_runtime NOLOGIN");
			try {
				s.execute("SELECT sp_configure_be3_runtime_role('c03_runtime')");
				assertThat(scalar(c, "SELECT has_function_privilege('c03_runtime',?,'EXECUTE')", sp)).isEqualTo(true);
				assertThat(scalar(c, "SELECT has_table_privilege('c03_runtime','public.analysis_correction_observations','SELECT')")).isEqualTo(true);
				assertThat(scalar(c, "SELECT has_table_privilege('c03_runtime','public.analysis_correction_observations','INSERT')")).isEqualTo(false);
				assertThat(scalar(c, "SELECT has_table_privilege('c03_runtime','public.analysis_job_dispatches','INSERT')")).isEqualTo(false);
			} finally {
				s.execute("DROP OWNED BY c03_runtime"); s.execute("DROP ROLE c03_runtime");
			}
		}
	}
}
