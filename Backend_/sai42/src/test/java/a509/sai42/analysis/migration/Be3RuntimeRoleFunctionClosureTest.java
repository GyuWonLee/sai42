package a509.sai42.analysis.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * 앱 런타임 역할 권한 점검(11-11, 워커 개방 전 필수). 설정기({@code sp_configure_be3_runtime_role})가 연 역할이
 * BE3 표에 쓸 때 <b>호출자 권한으로</b> 실행되는 함수를 모두 실행할 수 있어야 한다.
 * <p>트리거 함수 자체는 실행 권한 없이 불리지만, 그 안에서 부르는 함수·CHECK 제약·기본값·도메인 제약이 부르는 함수는
 * 쓰는 사람의 권한으로 실행된다(식을 준비할 때 검사하므로 그 가지가 실행되지 않아도 거절된다). 지금까지 DB 시험이 소유자
 * 계정으로 돌아 드러나지 않았다: 앱 역할은 항목 점유·종료에서 {@code fn_be3_is_table_owner}·{@code fn_be3_application_context_hash}에 막혔다.
 * <p>검사 방법: 역할이 INSERT·UPDATE·DELETE 할 수 있는 표의 트리거 함수·제약·기본값과 역할이 직접 부를 수 있는 함수에서 시작해,
 * 호출자 권한 함수(SECURITY DEFINER가 아님)의 본문을 따라가며 이 스키마 함수 참조를 모은다. 모은 함수는 모두 역할이 실행할 수 있어야 한다.
 */
@Testcontainers
class Be3RuntimeRoleFunctionClosureTest {
	@Container static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");
	static final String ROLE = "be3_runtime_closure_check";
	static JdbcTemplate jdbc;

	record Function(long oid, String name, String signature, String source, boolean securityDefiner, boolean trigger) {}

	@BeforeAll static void migrate() throws Exception {
		try (var c = DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
		}
		Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()).locations("classpath:db/migration").load().migrate();
		jdbc = new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
		jdbc.execute("CREATE ROLE " + ROLE + " NOLOGIN");
		jdbc.queryForList("SELECT sp_configure_be3_runtime_role('" + ROLE + "')");
	}

	@Test
	void 앱_역할이_쓰는_표와_부르는_함수가_호출자_권한으로_실행하는_함수는_모두_열려_있다() {
		Map<Long, Function> functions = new LinkedHashMap<>();
		jdbc.query("""
			SELECT p.oid, p.proname, p.oid::regprocedure::text AS signature, p.prosrc, p.prosecdef,
			       p.prorettype = 'pg_catalog.trigger'::regtype AS is_trigger
			FROM pg_proc p WHERE p.pronamespace = 'public'::regnamespace
			""", r -> { functions.put(r.getLong("oid"), new Function(r.getLong("oid"), r.getString("proname"), r.getString("signature"),
				r.getString("prosrc"), r.getBoolean("prosecdef"), r.getBoolean("is_trigger"))); });
		Map<String, List<Function>> byName = new TreeMap<>();
		functions.values().forEach(f -> byName.computeIfAbsent(f.name(), k -> new java.util.ArrayList<>()).add(f));

		// 역할이 쓸 수 있는 BE3 표(설정기가 INSERT·UPDATE를 연 표)
		List<String> writable = jdbc.queryForList("""
			SELECT c.relname FROM pg_class c WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r','p')
			  AND (has_table_privilege(?, c.oid, 'INSERT') OR has_table_privilege(?, c.oid, 'UPDATE') OR has_table_privilege(?, c.oid, 'DELETE'))
			ORDER BY 1""", String.class, ROLE, ROLE, ROLE);
		assertThat(writable).as("설정기가 여는 쓰기 표").contains("analysis_job_items", "analysis_jobs", "company_opportunity_analyses");

		// 시작점 ①: 쓰기 표의 트리거 함수(권한 없이 불리지만 본문은 호출자 권한으로 실행)
		Set<Long> visit = new TreeSet<>(jdbc.queryForList("""
			SELECT DISTINCT t.tgfoid::bigint FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid
			WHERE NOT t.tgisinternal AND c.relnamespace = 'public'::regnamespace AND c.relname = ANY(?::text[])
			""", Long.class, "{" + String.join(",", writable) + "}"));
		// 시작점 ②: 쓰기 표의 CHECK 제약·기본값·도메인 제약 식(호출자 권한으로 실행)
		List<String> expressions = new java.util.ArrayList<>(jdbc.queryForList("""
			SELECT pg_get_constraintdef(k.oid) FROM pg_constraint k JOIN pg_class c ON c.oid = k.conrelid
			WHERE k.contype = 'c' AND c.relnamespace = 'public'::regnamespace AND c.relname = ANY(?::text[])
			UNION ALL
			SELECT pg_get_expr(d.adbin, d.adrelid) FROM pg_attrdef d JOIN pg_class c ON c.oid = d.adrelid
			WHERE c.relnamespace = 'public'::regnamespace AND c.relname = ANY(?::text[])
			UNION ALL
			SELECT pg_get_constraintdef(k.oid) FROM pg_constraint k JOIN pg_type t ON t.oid = k.contypid
			WHERE k.contype = 'c' AND t.typnamespace = 'public'::regnamespace AND EXISTS (
			    SELECT 1 FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid
			    WHERE a.atttypid = t.oid AND c.relnamespace = 'public'::regnamespace AND c.relname = ANY(?::text[]))
			""", String.class, "{" + String.join(",", writable) + "}", "{" + String.join(",", writable) + "}", "{" + String.join(",", writable) + "}"));
		// 시작점 ③: 역할이 직접 부를 수 있는 이 스키마 함수(설정기가 연 것)
		Set<Long> granted = new TreeSet<>(jdbc.queryForList("""
			SELECT p.oid::bigint FROM pg_proc p WHERE p.pronamespace = 'public'::regnamespace AND has_function_privilege(?, p.oid, 'EXECUTE')
			""", Long.class, ROLE));
		visit.addAll(granted);

		// 호출자 권한으로 실행되는 본문을 따라가며 참조 함수를 모은다(SECURITY DEFINER 안쪽은 소유자 권한이라 따라가지 않는다)
		Set<Long> required = new TreeSet<>();
		Map<Long, String> reachedFrom = new TreeMap<>();
		var queue = new ArrayDeque<Long>(visit);
		Set<Long> seen = new TreeSet<>(visit);
		java.util.function.BiConsumer<String, String> scan = (text, from) -> {
			if (text == null) return;
			for (var entry : byName.entrySet()) {
				if (!Pattern.compile("(?<![A-Za-z0-9_])" + Pattern.quote(entry.getKey()) + "\\s*\\(").matcher(text).find()) continue;
				for (Function called : entry.getValue()) {
					if (called.trigger()) continue;
					required.add(called.oid());
					reachedFrom.putIfAbsent(called.oid(), from);
					if (!called.securityDefiner() && seen.add(called.oid())) queue.add(called.oid());
				}
			}
		};
		expressions.forEach(e -> scan.accept(e, "constraint/default"));
		while (!queue.isEmpty()) {
			Function f = functions.get(queue.poll());
			if (f == null || f.securityDefiner()) continue;
			scan.accept(f.source(), f.name());
		}

		List<String> missing = required.stream().filter(oid -> !granted.contains(oid))
			.map(oid -> functions.get(oid).signature() + "  <- " + reachedFrom.get(oid)).sorted().toList();
		assertThat(missing).as("앱 런타임 역할이 실행할 수 없는데 호출자 권한으로 실행되는 함수(설정기 목록에 더해야 함)").isEmpty();
	}
}
