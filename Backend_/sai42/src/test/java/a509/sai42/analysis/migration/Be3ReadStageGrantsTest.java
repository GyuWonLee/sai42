package a509.sai42.analysis.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.analysis.job.repository.AnalysisJobQueryRepository;
import a509.sai42.analysis.repository.AnalysisQueryRepository;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.recommendation.dto.RecommendationFilters;
import a509.sai42.recommendation.repository.RecommendationChangeQueryRepository;
import a509.sai42.recommendation.repository.RecommendationListQueryRepository;
import a509.sai42.support.IntegrationTest;

/**
 * BE3 조회 단계(11-10 협의 8번): Flyway(테스트 DB에 이미 적용) → 실제 {@code infra/prod/after-migration-grants.sql} → 실제
 * {@code infra/prod/Migrate.java}의 목록 대조·앱 역할 검사 SQL. 접수·워커 개방 전에 앱 역할이 BE3 조회 API 5개에 필요한 것만
 * 읽고, 쓰기·다른 BE3 함수·원장은 막혀 있는지 본다. 그 역할로 실제 조회 저장소를 실행해, security_invoker 뷰의 기반 표·함수가
 * 목록에서 빠지면 실패한다. 운영 역할 이름(sai42_app)만 시험용 역할로, DB·이관 역할 확인 조건만 끈다.
 */
@IntegrationTest
class Be3ReadStageGrantsTest {

	@Autowired JdbcTemplate jdbc;
	@Autowired TransactionTemplate tx;
	@Autowired RecommendationListQueryRepository list;
	@Autowired AnalysisQueryRepository analyses;
	@Autowired AnalysisJobQueryRepository jobs;
	@Autowired RecommendationChangeQueryRepository changes;

	@Test
	void 공통_grants_뒤에_BE3는_조회_API에_필요한_것만_읽히고_Migrate_검사를_통과한다() throws Exception {
		String role = "be3_read_stage_" + UUID.randomUUID().toString().substring(0, 8);
		String grants = Files.readString(infra("after-migration-grants.sql"), StandardCharsets.UTF_8)
			.replace("current_user <> 'sai42_migrator' OR current_database() <> 'sai42'", "false")
			.replace("sai42_app", role);
		Class<?> migrate = compileMigrate();
		tx.executeWithoutResult(s -> jdbc.execute("CREATE ROLE " + role + " NOLOGIN"));
		try {
			// 운영 Migrate가 이관 전에 하는 목록 대조(조회 단계 목록 포함)
			Method same = migrate.getDeclaredMethod("requireSameList", String.class, String.class, String.class);
			same.setAccessible(true);
			Method subset = migrate.getDeclaredMethod("requireSubset", String.class, String.class, String.class);
			subset.setAccessible(true);
			for (String[] pair : List.of(new String[] {"be3_tables", "BE3_INACTIVE_TABLES"}, new String[] {"be3_views", "BE3_INACTIVE_VIEWS"},
				new String[] {"be3_functions", "BE3_INACTIVE_FUNCTIONS"}, new String[] {"be3_read_only_tables", "BE3_READ_ONLY_TABLES"},
				new String[] {"be3_read_only_views", "BE3_READ_ONLY_VIEWS"}, new String[] {"be3_read_only_functions", "BE3_READ_ONLY_FUNCTIONS"}))
				same.invoke(null, pair[0], field(migrate, pair[1]), grants);
			subset.invoke(null, "tables", field(migrate, "BE3_READ_ONLY_TABLES"), field(migrate, "BE3_INACTIVE_TABLES"));
			// 배포마다 grants가 다시 돈다: 두 번 실행해도 같은 결과
			for (int i = 0; i < 2; i++) tx.executeWithoutResult(s -> jdbc.execute(grants));

			Set<String> be3Tables = arrayItems(grants, "be3_tables"), readTables = arrayItems(grants, "be3_read_only_tables");
			Set<String> be3Functions = arrayItems(grants, "be3_functions"), readFunctions = arrayItems(grants, "be3_read_only_functions");
			for (String view : arrayItems(grants, "be3_read_only_views"))
				assertThat(jdbc.queryForObject("SELECT to_regclass('public.'||?) IS NOT NULL", Boolean.class, view)).as(view + " Flyway 설치").isTrue();
			for (String table : be3Tables) {
				assertThat(privilege(role, table, "SELECT")).as(table + " SELECT").isEqualTo(readTables.contains(table));
				for (String write : List.of("INSERT", "UPDATE", "DELETE", "TRUNCATE"))
					assertThat(privilege(role, table, write)).as(table + " " + write).isFalse();
			}
			for (String function : be3Functions)
				assertThat(executable(role, function)).as(function).isEqualTo(readFunctions.contains(function));

			// 실제 Migrate의 앱 역할 검사 SQL
			assertThat(asRole(role, (String) invoke(migrate, "be3InactiveObjectCheckSql"))).containsEntry("count", 0L);
			Map<String, Object> read = asRole(role, (String) invoke(migrate, "be3ReadOnlyCheckSql"));
			// 표 11 + 뷰 6(V202611171000_03 통합 뷰 3개 포함)
			assertThat(read).containsEntry("readable", 17L).containsEntry("functions_missing", 0L);

			// 조회 API 5개의 저장소를 그 역할로 실행한다
			UUID company = UUID.randomUUID(), notice = UUID.randomUUID(), any = UUID.randomUUID();
			tx.executeWithoutResult(s -> {
				jdbc.execute("SET LOCAL ROLE " + role);
				assertThat(list.pending(company, DataBasis.COMPANY_SHARED).queued()).isZero();
				assertThat(list.page(company, DataBasis.COMPANY_SHARED, new RecommendationFilters(null, null, null), null, 20)).isEmpty();
				// 분석이 없는 공고도 "분석 없음" 항목으로 돌려준다
				assertThat(analyses.find(company, DataBasis.COMPANY_SHARED, List.of(notice))).containsOnlyKeys(notice);
				analyses.conditions(any); analyses.evidence(any); analyses.evidenceFor(List.of(any)); analyses.fixedAdoption(any);
				analyses.tasks(any); analyses.evaluations(any);
				assertThat(jobs.find(company, any, DataBasis.COMPANY_SHARED)).isEmpty();
				assertThat(changes.find(company, notice, null, 20)).isEmpty();
				// 뷰 안의 함수는 행이 없으면 불리지 않으므로 직접 부른다
				jdbc.queryForList("SELECT * FROM fn_quality_policy('READY', '{}'::jsonb)");
				for (String view : List.of("v_operational_readiness", "v_current_recommendation_detail", "v_analysis_identity",
					"v_be3_eligibility_rule", "v_be3_evaluation_criterion", "v_be3_requirement"))
					jdbc.queryForList("SELECT * FROM " + view + " LIMIT 1");
				s.setRollbackOnly();
			});
			// 쓰기·원장·접수 함수는 그대로 막힌다
			for (String sql : List.of("DELETE FROM analysis_jobs", "SELECT * FROM analysis_llm_ledger LIMIT 1",
				"SELECT * FROM analysis_filter_results LIMIT 1"))
				assertThatThrownBy(() -> tx.executeWithoutResult(s -> {
					jdbc.execute("SET LOCAL ROLE " + role);
					jdbc.execute(sql);
				})).as(sql).hasStackTraceContaining("permission denied");
		} finally {
			tx.executeWithoutResult(s -> {
				jdbc.execute("REASSIGN OWNED BY " + role + " TO CURRENT_USER");
				jdbc.execute("DROP OWNED BY " + role);
				jdbc.execute("DROP ROLE " + role);
			});
		}
	}

	private boolean privilege(String role, String table, String privilege) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT has_table_privilege(?, to_regclass('public.'||?), ?)",
			Boolean.class, role, table, privilege));
	}

	private boolean executable(String role, String function) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT coalesce(bool_or(has_function_privilege(?, p.oid, 'EXECUTE')), false) FROM pg_proc p
			WHERE p.pronamespace = 'public'::regnamespace AND p.proname = ?""", Boolean.class, role, function));
	}

	private Map<String, Object> asRole(String role, String sql) {
		return tx.execute(s -> {
			jdbc.execute("SET LOCAL ROLE " + role);
			return jdbc.queryForMap(sql);
		});
	}

	private static Set<String> arrayItems(String sql, String name) {
		Matcher block = Pattern.compile("\\b" + name + "\\s+CONSTANT\\s+text\\[\\]\\s*:=\\s*ARRAY\\[(.*?)\\];", Pattern.DOTALL).matcher(sql);
		if (!block.find()) throw new IllegalStateException(name + " not found");
		Set<String> items = new LinkedHashSet<>();
		Matcher item = Pattern.compile("'([a-z0-9_]+)'").matcher(block.group(1));
		while (item.find()) items.add(item.group(1));
		return items;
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

	/** 운영 이관 프로그램(단일 파일 Java)을 시험 클래스패스로 컴파일해 그 검사 SQL을 그대로 쓴다. */
	private static Class<?> compileMigrate() throws Exception {
		Path out = Files.createTempDirectory("migrate-java");
		int status = ToolProvider.getSystemJavaCompiler().run(null, null, null, "-d", out.toString(), "-cp",
			System.getProperty("java.class.path"), infra("Migrate.java").toString());
		assertThat(status).as("Migrate.java 컴파일").isZero();
		URLClassLoader loader = new URLClassLoader(new java.net.URL[] {out.toUri().toURL()}, Be3ReadStageGrantsTest.class.getClassLoader());
		return loader.loadClass("Migrate");
	}

	private static Path infra(String name) {
		for (Path candidate : List.of(Path.of("../../infra/prod/" + name), Path.of("infra/prod/" + name)))
			if (Files.exists(candidate)) return candidate;
		throw new IllegalStateException(name + " not found");
	}
}
