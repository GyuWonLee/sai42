package a509.sai42.user.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 약관 버전(144)·동의 이력(145) 운영 앱 권한: Flyway(테스트 DB에 이미 적용) → 실제
 * {@code infra/prod/after-migration-grants.sql} → 실제 {@code infra/prod/Migrate.java}의 앱 역할 검사 SQL.
 * 공통 GRANT가 연 쓰기를 다시 닫아 144는 조회만, 145는 조회·추가만 남는지 본다. 운영 역할 이름(sai42_app)만 테스트용 역할로,
 * DB·이관 역할 확인 조건만 끈다.
 */
@IntegrationTest
class PolicyConsentDeployGrantsTest {

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	@Test
	void 공통_GRANT_뒤에도_약관_버전은_조회만_동의_이력은_조회와_추가만_되고_Migrate_검사를_통과한다() throws Exception {
		String role = "be1_deploy_app_" + UUID.randomUUID().toString().substring(0, 8);
		String grants = Files.readString(infra("after-migration-grants.sql"))
			.replace("current_user <> 'sai42_migrator' OR current_database() <> 'sai42'", "false")
			.replace("sai42_app", role);
		Class<?> migrate = compileMigrate();
		tx.executeWithoutResult(s -> jdbc.execute("CREATE ROLE " + role + " NOLOGIN"));
		try {
			// 운영 Migrate가 이관 전에 하는 목록 대조
			Method same = migrate.getDeclaredMethod("requireSameList", String.class, String.class, String.class);
			same.setAccessible(true);
			same.invoke(null, "be1_select_only_tables", field(migrate, "BE1_SELECT_ONLY_TABLES"), grants);
			same.invoke(null, "be1_append_only_tables", field(migrate, "BE1_APPEND_ONLY_TABLES"), grants);
			// 배포마다 grants가 다시 돈다: 두 번 실행해도 같은 결과
			for (int i = 0; i < 2; i++) {
				tx.executeWithoutResult(s -> jdbc.execute(grants));
			}

			assertThat(privileges(role, "policy_document_versions")).containsExactly(true, false, false, false, false);
			assertThat(privileges(role, "user_consent_events")).containsExactly(true, true, false, false, false);
			// 054·056 확정본 값·근거도 조회·추가만, 056 비우기는 소유자 함수 실행으로만
			assertThat(privileges(role, "company_profile_revision_values")).containsExactly(true, true, false, false, false);
			assertThat(privileges(role, "company_profile_revision_evidence")).containsExactly(true, true, false, false, false);
			assertThat(jdbc.queryForObject("SELECT has_function_privilege(?, 'fn_be1_purge_profile_evidence(uuid,uuid[])', 'EXECUTE')",
				Boolean.class, role)).isTrue();
			// 보유 기간이 지난 145·141 행은 소유자 함수로만 지운다(145 직접 DELETE 권한은 계속 없음)
			assertThat(jdbc.queryForObject("SELECT has_function_privilege(?, 'fn_be1_purge_expired_retention(integer)', 'EXECUTE')",
				Boolean.class, role)).isTrue();
			Map<String, Object> check = asRole(role, (String)invoke(migrate, "be1RestrictedTableCheckSql"));
			// GMS 사용량 장부도 조회·추가만
			assertThat(privileges(role, "be1_gms_usage_events")).containsExactly(true, true, false, false, false);
			assertThat(check).containsEntry("present", 5L).containsEntry("unexpected", 0L);
			// 다른 업무 테이블은 공통 GRANT 그대로
			assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, 'user_notification_preferences', 'UPDATE')",
				Boolean.class, role)).isTrue();
		} finally {
			tx.executeWithoutResult(s -> {
				jdbc.execute("REASSIGN OWNED BY " + role + " TO CURRENT_USER");
				jdbc.execute("DROP OWNED BY " + role);
				jdbc.execute("DROP ROLE " + role);
			});
		}
	}

	@Test
	void 다른_역할에서_물려받은_컬럼_단위_쓰기_권한도_배포_검사가_잡는다() throws Exception {
		// has_table_privilege는 컬럼 단위 권한(직접·상속)을 보지 않는다. 테이블 단위 REVOKE로도 상속분은 못 닫는다
		inheritedColumnWrite("policy_document_versions", "UPDATE (retired_at)", "UPDATE", "SELECT");
		inheritedColumnWrite("policy_document_versions", "INSERT (title)", "INSERT", "SELECT");
		inheritedColumnWrite("user_consent_events", "UPDATE (decision)", "UPDATE", "SELECT, INSERT");
	}

	// 앱 역할이 물려받는 상위 역할에 컬럼 쓰기 하나만 열어 두면, grants 스크립트가 배포를 멈추고 Migrate 검사 SQL도 그 표를 잡는다
	private void inheritedColumnWrite(String table, String columnGrant, String privilege, String intended)
		throws Exception {
		String role = "be1_deploy_app_" + UUID.randomUUID().toString().substring(0, 8);
		String parent = "be1_deploy_parent_" + UUID.randomUUID().toString().substring(0, 8);
		String grants = Files.readString(infra("after-migration-grants.sql"))
			.replace("current_user <> 'sai42_migrator' OR current_database() <> 'sai42'", "false")
			.replace("sai42_app", role);
		Class<?> migrate = compileMigrate();
		tx.executeWithoutResult(s -> {
			jdbc.execute("CREATE ROLE " + role + " NOLOGIN");
			jdbc.execute("CREATE ROLE " + parent + " NOLOGIN");
			jdbc.execute("GRANT " + columnGrant + " ON " + table + " TO " + parent);
			jdbc.execute("GRANT " + parent + " TO " + role);
		});
		try {
			assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, ?, ?)", Boolean.class, role, table, privilege))
				.as("테이블 단위 검사만으로는 보이지 않음: " + columnGrant).isFalse();
			assertThat(jdbc.queryForObject("SELECT has_any_column_privilege(?, ?, ?)", Boolean.class, role, table,
				privilege)).isTrue();

			// 실제 grants 스크립트: 끝의 제한 테이블 검사에서 배포를 멈춘다
			assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.execute(grants)))
				.hasStackTraceContaining("BE1 restricted tables do not have the expected");
			// grants가 롤백돼 의도한 권한이 없으므로 그 권한만 직접 준 뒤, 상속된 컬럼 쓰기만으로 이 표가 걸리는지 본다
			tx.executeWithoutResult(s -> jdbc.execute("GRANT " + intended + " ON " + table + " TO " + role));
			String onlyThis = ((String)invoke(migrate, "be1RestrictedTableCheckSql"))
				.replace("AND c.relname IN (", "AND c.relname = '" + table + "' AND c.relname IN (");
			assertThat(asRole(role, onlyThis)).as(columnGrant).containsEntry("present", 1L)
				.containsEntry("unexpected", 1L);
		} finally {
			tx.executeWithoutResult(s -> {
				jdbc.execute("REVOKE " + parent + " FROM " + role);
				for (String r : List.of(role, parent)) {
					jdbc.execute("REASSIGN OWNED BY " + r + " TO CURRENT_USER");
					jdbc.execute("DROP OWNED BY " + r);
					jdbc.execute("DROP ROLE " + r);
				}
			});
		}
	}

	// SELECT·INSERT·UPDATE·DELETE·TRUNCATE 순서
	private List<Boolean> privileges(String role, String table) {
		return List.of("SELECT", "INSERT", "UPDATE", "DELETE", "TRUNCATE").stream()
			.map(privilege -> jdbc.queryForObject("SELECT has_table_privilege(?, ?, ?)", Boolean.class, role, table,
				privilege))
			.toList();
	}

	private Map<String, Object> asRole(String role, String sql) {
		return tx.execute(s -> {
			jdbc.execute("SET LOCAL ROLE " + role);
			return jdbc.queryForMap(sql);
		});
	}

	private static Object invoke(Class<?> type, String name) throws Exception {
		Method method = type.getDeclaredMethod(name);
		method.setAccessible(true);
		return method.invoke(null);
	}

	private static String field(Class<?> type, String name) throws Exception {
		var field = type.getDeclaredField(name);
		field.setAccessible(true);
		return (String)field.get(null);
	}

	/** 운영 이관 프로그램(단일 파일 Java)을 테스트 클래스패스로 컴파일해 그 검사 SQL을 그대로 쓴다. */
	private static Class<?> compileMigrate() throws Exception {
		Path out = Files.createTempDirectory("migrate-java");
		var compiler = ToolProvider.getSystemJavaCompiler();
		int status = compiler.run(null, null, null, "-d", out.toString(), "-cp", System.getProperty("java.class.path"),
			infra("Migrate.java").toString());
		assertThat(status).as("Migrate.java 컴파일").isZero();
		URLClassLoader loader = new URLClassLoader(new java.net.URL[] {out.toUri().toURL()},
			PolicyConsentDeployGrantsTest.class.getClassLoader());
		return loader.loadClass("Migrate");
	}

	private static Path infra(String name) {
		for (Path candidate : List.of(Path.of("../../infra/prod/" + name), Path.of("infra/prod/" + name))) {
			if (Files.exists(candidate)) {
				return candidate;
			}
		}
		throw new IllegalStateException(name + " not found");
	}
}
