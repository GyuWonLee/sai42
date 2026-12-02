package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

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
 * BE2 함수 전용 쓰기 객체(013 entity_evidence, 파싱 저장 4개 테이블·009, 006 extraction_status) 운영 배포 순서 검증(BE3 리뷰): Flyway(테스트 DB에 이미 적용) → 실제 {@code infra/prod/after-migration-grants.sql}
 * → 실제 {@code infra/prod/Migrate.java}의 앱 역할 검사 SQL. 공통 GRANT가 연 013 직접 쓰기가 정리 함수로 다시 닫히고, 앱 역할은
 * 조회와 저장·봉인 함수 실행만 남는지 본다. 운영 역할 이름(sai42_app)만 테스트용 역할로, DB·이관 역할 확인 조건만 끈다.
 */
@IntegrationTest
class EntityEvidenceDeployGrantsTest {

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	@Test
	void 공통_GRANT_뒤에도_013과_파싱_저장은_앱_역할이_조회와_함수_실행만_되고_Migrate_검사를_통과한다() throws Exception {
		assertThat(jdbc.queryForObject("SELECT current_schema()", String.class)).as("스크립트가 public 스키마 기준").isEqualTo("public");
		String role = "be2_deploy_app_" + UUID.randomUUID().toString().substring(0, 8);
		String grants = Files.readString(infra("after-migration-grants.sql"))
			.replace("current_user <> 'sai42_migrator' OR current_database() <> 'sai42'", "false")
			.replace("sai42_app", role);
		Class<?> migrate = compileMigrate();
		tx.executeWithoutResult(s -> jdbc.execute("CREATE ROLE " + role + " NOLOGIN"));
		try {
			// 실제 grants 스크립트의 목록·정리 함수 호출이 Migrate.java와 맞는지(운영 Migrate가 이관 전에 먼저 하는 검사)
			Method same = migrate.getDeclaredMethod("requireSameList", String.class, String.class, String.class);
			same.setAccessible(true);
			same.invoke(null, "be2_function_only_tables", field(migrate, "BE2_FUNCTION_ONLY_TABLES"), grants);
			assertThat(grants).contains("fn_be2_restrict_entity_evidence_privileges('" + role + "')");

			// 배포마다 grants가 다시 돈다: 두 번 실행해도 같은 결과
			for (int i = 0; i < 2; i++) {
				tx.executeWithoutResult(s -> jdbc.execute(grants));
			}

			Map<String, Object> tables = asRole(role, (String) invoke(migrate, "be2FunctionOnlyTableCheckSql"));
			Method names = migrate.getDeclaredMethod("names", String.class);
			names.setAccessible(true);
			long listed = ((List<?>) names.invoke(null, field(migrate, "BE2_FUNCTION_ONLY_TABLES"))).size();
			assertThat(listed).as("013 + 파싱 저장 4개 + 009 + 159 호출 기록·재시도 승인").isEqualTo(8);
			assertThat(tables).containsEntry("present", listed).containsEntry("not_select_only", 0L);
			// 006: 조회·추가와 extraction_status 밖의 칸 갱신만(파싱 선택 함수가 extraction_status를 맡음)
			assertThat(asRole(role, (String) invoke(migrate, "be2DocumentCheckSql")).values()).containsExactly(true);
			assertThat(jdbc.queryForObject("SELECT has_column_privilege(?, 'document', 'extraction_status', 'UPDATE')",
				Boolean.class, role)).isFalse();
			Map<String, Object> functions = asRole(role, (String) invoke(migrate, "be2FunctionOnlyExecuteCheckSql"));
			assertThat(functions.values()).containsExactly(0L);
			// 159(BE3·AI 리뷰): 앱 역할은 호출 기록 함수는 실행하고, 재시도 승인 함수는 실행하지 못한다
			assertThat(grants).contains("fn_be2_restrict_structuring_call_privileges('" + role + "')");
			assertThat(asRole(role, (String) invoke(migrate, "be2OwnerOnlyExecuteCheckSql")).values()).containsExactly(0L);
			assertThat(jdbc.queryForObject(
				"SELECT has_function_privilege(?, 'fn_be2_approve_structuring_retry(uuid,uuid,text)', 'EXECUTE')", Boolean.class, role))
				.isFalse();
			// 운영자 단회 복구(4번째 시도, AI 11-12)도 앱이 스스로 열지 못한다
			assertThat(jdbc.queryForObject(
				"SELECT has_function_privilege(?, 'fn_be2_approve_structuring_recovery(uuid,uuid,text)', 'EXECUTE')", Boolean.class,
				role)).isFalse();
			// 기록 함수 내부 잠금 함수도 앱이 직접 실행하지 못한다(BE3 리뷰)
			assertThat(jdbc.queryForObject(
				"SELECT has_function_privilege(?, 'fn_be2_lock_structuring_run(uuid,uuid)', 'EXECUTE')", Boolean.class, role))
				.isFalse();
			assertThat(jdbc.queryForObject(
				"SELECT has_function_privilege(?, 'fn_be2_mark_structuring_call_sending(uuid,uuid)', 'EXECUTE')", Boolean.class, role))
				.isTrue();
			assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, 'notice_structuring_call', 'INSERT')", Boolean.class, role))
				.isFalse();
			assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, 'notice_structuring_retry_approval', 'INSERT')",
				Boolean.class, role)).isFalse();
			// 다른 업무 테이블은 공통 GRANT 그대로(직접 쓰기 유지) — 013만 바뀐다
			assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, 'requirement', 'INSERT')", Boolean.class, role)).isTrue();
			assertThat(jdbc.queryForObject("SELECT has_function_privilege('public', 'fn_be2_store_entity_evidence(uuid,jsonb)', 'EXECUTE')",
				Boolean.class)).as("PUBLIC").isFalse();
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
		// BE3 사후 리뷰: has_table_privilege는 컬럼 단위 권한(직접·상속)을 보지 않는다
		String role = "be2_deploy_app_" + UUID.randomUUID().toString().substring(0, 8);
		String parent = "be2_deploy_parent_" + UUID.randomUUID().toString().substring(0, 8);
		String grants = Files.readString(infra("after-migration-grants.sql"))
			.replace("current_user <> 'sai42_migrator' OR current_database() <> 'sai42'", "false")
			.replace("sai42_app", role);
		Class<?> migrate = compileMigrate();
		tx.executeWithoutResult(s -> {
			jdbc.execute("CREATE ROLE " + role + " NOLOGIN");
			jdbc.execute("CREATE ROLE " + parent + " NOLOGIN");
			// 앱 역할이 상속받는 다른 역할에 013 컬럼 하나의 INSERT·UPDATE만 열어 둔다(정리 함수가 회수할 수 없는 경로)
			jdbc.execute("GRANT INSERT (explanation), UPDATE (explanation) ON entity_evidence TO " + parent);
			jdbc.execute("GRANT " + parent + " TO " + role);
		});
		try {
			assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, 'entity_evidence', 'INSERT')", Boolean.class, role))
				.as("테이블 단위 검사만으로는 보이지 않음").isFalse();
			assertThat(jdbc.queryForObject("SELECT has_any_column_privilege(?, 'entity_evidence', 'INSERT')", Boolean.class, role))
				.isTrue();

			// 실제 grants 스크립트: 끝의 검사에서 배포를 멈춘다
			org.assertj.core.api.Assertions.assertThatThrownBy(() -> tx.executeWithoutResult(s -> jdbc.execute(grants)))
				.hasStackTraceContaining("BE2 function-only tables are not SELECT-only");
			// 실제 Migrate.java 검사 SQL도 앱 역할 기준으로 걸린다(grants가 롤백돼 조회 권한도 없어 목록 전부가 걸림).
			// 조회 권한을 준 상태에서도 상속된 컬럼 쓰기만으로 013이 걸리는지 따로 본다
			Map<String, Object> tables = asRole(role, (String) invoke(migrate, "be2FunctionOnlyTableCheckSql"));
			assertThat((Long) tables.get("not_select_only")).isPositive();
			tx.executeWithoutResult(s -> jdbc.execute("GRANT SELECT ON entity_evidence TO " + role));
			String onlyEvidence = ((String) invoke(migrate, "be2FunctionOnlyTableCheckSql"))
				.replace("c.relname IN (", "c.relname = 'entity_evidence' AND c.relname IN (");
			assertThat(asRole(role, onlyEvidence)).containsEntry("present", 1L).containsEntry("not_select_only", 1L);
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
		return (String) field.get(null);
	}

	/** 운영 이관 프로그램(단일 파일 Java)을 테스트 클래스패스로 컴파일해 그 검사 SQL을 그대로 쓴다. */
	private static Class<?> compileMigrate() throws Exception {
		Path out = Files.createTempDirectory("migrate-java");
		var compiler = ToolProvider.getSystemJavaCompiler();
		int status = compiler.run(null, null, null, "-d", out.toString(), "-cp", System.getProperty("java.class.path"),
			infra("Migrate.java").toString());
		assertThat(status).as("Migrate.java 컴파일").isZero();
		URLClassLoader loader = new URLClassLoader(new java.net.URL[] {out.toUri().toURL()},
			EntityEvidenceDeployGrantsTest.class.getClassLoader());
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
