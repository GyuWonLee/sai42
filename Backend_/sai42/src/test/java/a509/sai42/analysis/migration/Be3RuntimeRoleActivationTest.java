package a509.sai42.analysis.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 활성화 기대 권한(체크리스트 §6, 11-09): 활성화 설정기 {@code sp_configure_be3_runtime_role}을 별도 역할에 실행해
 * 앱이 쓰는 BE3 객체만 열리고 경계(게시·발송 원장 쓰기, 최종화 입력 검사, 설정기 자신, LLM 원장)는 닫혀 있는지 본다.
 * 앱 코드가 부르는 BE3 함수·뷰를 소스에서 찾아 설정기 누락이 생기면 실패한다(LLM 원장 함수는 전용 원장 역할 몫이라 제외).
 */
@IntegrationTest
class Be3RuntimeRoleActivationTest {

	static final String ROLE = "be3_runtime_activation_check";
	/** 복구 실행자(원장 RECOVERY 주체) 연결로만 부르는 함수(V202611091300_03). 앱 런타임 역할 설정기는 열지 않는다. */
	static final Set<String> RECOVERY_ONLY = Set.of("sp_be3_requeue_expired_analysis_item");

	static final List<String> READ_TABLES = List.of("quality_policies", "company_opportunity_analyses", "eligibility_results",
		"requirement_results", "evaluation_preparation_results", "analysis_evidence_links", "analysis_filter_results", "analysis_jobs",
		"analysis_job_items", "analysis_job_dispatches", "analysis_invalidations", "current_recommendations", "recommendation_changes",
		"analysis_correction_observations");
	static final List<String> RESULT_WRITE_TABLES = List.of("company_opportunity_analyses", "eligibility_results", "requirement_results",
		"evaluation_preparation_results", "analysis_evidence_links", "analysis_filter_results");
	static final List<String> FUNCTIONS = List.of("sp_accept_reanalysis_request", "sp_invalidate_analyses", "sp_block_recommendations",
		"sp_be3_observe_correction_draft", "sp_finalize_analysis", "sp_be3_postpone_analysis_item", "sp_be3_hold_analysis_item_for_operator", "fn_be3_lock_revision_chain", "fn_lock_company_opportunity_basis",
		"fn_quality_policy", "fn_be3_normalize_application_context", "fn_be3_invalidation_targets", "fn_be3_is_table_owner",
		"fn_be3_adopted_output");

	@Autowired JdbcTemplate jdbc;

	@Test
	void 설정기는_앱이_쓰는_객체만_열고_경계는_닫는다() {
		jdbc.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='" + ROLE + "') THEN CREATE ROLE " + ROLE
			+ " NOLOGIN; END IF; END $$");
		jdbc.queryForList("SELECT sp_configure_be3_runtime_role('" + ROLE + "')");

		for (String table : READ_TABLES)
			assertThat(table(table, "SELECT")).as(table + " SELECT").isTrue();
		for (String table : RESULT_WRITE_TABLES)
			assertThat(table(table, "INSERT") && table(table, "UPDATE")).as(table + " INSERT,UPDATE").isTrue();
		assertThat(table("analysis_jobs", "UPDATE") && table("analysis_job_items", "UPDATE")).isTrue();
		assertThat(table("analysis_jobs", "INSERT") || table("analysis_job_items", "INSERT")).as("작업은 접수 함수로만 만든다").isFalse();
		for (String view : List.of("v_operational_readiness", "v_analysis_identity", "v_current_recommendation_detail"))
			assertThat(table(view, "SELECT")).as(view).isTrue();
		for (String function : FUNCTIONS)
			assertThat(executableOverloads(function)).as(function).isTrue();

		// 경계: 게시·변경 이력·발송 원장·관측은 함수로만 쓰고, 최종화 입력 검사·설정기·LLM 원장은 열지 않는다
		for (String table : List.of("current_recommendations", "recommendation_changes", "analysis_correction_observations"))
			for (String privilege : List.of("INSERT", "UPDATE", "DELETE", "TRUNCATE"))
				assertThat(table(table, privilege)).as(table + " " + privilege).isFalse();
		assertThat(table("analysis_job_dispatches", "INSERT")).isFalse();
		assertThat(table("analysis_llm_ledger", "SELECT")).isFalse();
		assertThat(anyExecutable("fn_be3_check_finalization_inputs")).isFalse();
		assertThat(anyExecutable("sp_configure_be3_runtime_role")).isFalse();
		assertThat(anyExecutable("sp_be3_requeue_expired_analysis_item")).as("재큐잉은 복구 주체만").isFalse();
		assertThat(anyExecutable("sp_configure_be3_item_recovery_role")).isFalse();
		assertThat(anyExecutable("sp_be3_release_operator_held_analysis_item")).as("운영자 재개 해제는 소유자 SQL로만").isFalse();
	}

	/**
	 * 결과 저장은 앱 역할로 돈다(11-12 발견). 앱 역할은 원장 표를 읽을 수 없으므로 101 결과 문서는 소유자 함수가 조립한다.
	 * 원장 직접 SELECT는 거절되고, 함수는 권한 오류 없이 자기 검사(실행 중 분석만)까지 간다.
	 */
	@Test
	void 앱_역할은_원장을_직접_읽지_못하고_결과_문서는_함수로_만든다() {
		jdbc.execute("DO $$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='" + ROLE + "') THEN CREATE ROLE " + ROLE
			+ " NOLOGIN; END IF; END $$");
		jdbc.queryForList("SELECT sp_configure_be3_runtime_role('" + ROLE + "')");
		String noSuchAnalysis = UUID.randomUUID().toString();
		String result = jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<String>) connection -> {
			boolean auto = connection.getAutoCommit();
			connection.setAutoCommit(false);
			try (var statement = connection.createStatement()) {
				statement.execute("SET LOCAL ROLE " + ROLE);
				statement.execute("SAVEPOINT direct");
				try {
					statement.executeQuery("SELECT 1 FROM analysis_llm_ledger LIMIT 1");
					return "ledger readable";
				} catch (java.sql.SQLException denied) {
					if (!"42501".equals(denied.getSQLState())) return "unexpected " + denied.getSQLState();
					statement.execute("ROLLBACK TO SAVEPOINT direct");
				}
				try {
					statement.executeQuery("SELECT fn_be3_adopted_output('" + noSuchAnalysis + "'::uuid, '" + noSuchAnalysis
						+ "'::uuid, 'h', 'SCORING', true)");
					return "no error";
				} catch (java.sql.SQLException e) {
					return e.getSQLState() + ":" + e.getMessage();
				}
			} finally {
				connection.rollback();
				connection.setAutoCommit(auto);
			}
		});
		// 권한 오류(42501 permission denied)가 아니라 함수 자신의 검사(실행 중 분석만)에서 멈춘다
		assertThat(result).startsWith("42501:").contains("Only a running analysis builds its adopted output");
	}

	@Test
	void 앱_코드가_부르는_BE3_함수와_뷰는_모두_설정기가_연다() throws IOException {
		Set<String> be3Functions = arrayItems(Files.readString(grantsFile(), StandardCharsets.UTF_8), "be3_functions");
		Set<String> be3Views = arrayItems(Files.readString(grantsFile(), StandardCharsets.UTF_8), "be3_views");
		// V202611171000_03(원문 추출 모드): 공고 추출 표 가드·추출 입력 확인·이름만 바뀐 BE2 채택 최종화 검사 3개가 늘었다
		assertThat(be3Functions).hasSize(72);
		Set<String> called = new TreeSet<>();
		Set<String> views = new TreeSet<>();
		try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
			for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
				String source = Files.readString(file, StandardCharsets.UTF_8);
				Matcher m = Pattern.compile("\\b([a-z][a-z0-9_]+)\\s*\\(").matcher(source);
				while (m.find())
					if (be3Functions.contains(m.group(1)) && !m.group(1).startsWith("sp_be3_llm_") && !RECOVERY_ONLY.contains(m.group(1))) called.add(m.group(1));
				for (String view : be3Views)
					if (source.contains(view)) views.add(view);
			}
		}
		assertThat(called).as("앱 코드가 부르는 BE3 함수").isNotEmpty();
		assertThat(FUNCTIONS).as("설정기 기대 목록에 빠진 함수").containsAll(called);
		// 설정기(sp_configure_be3_runtime_role)가 SELECT를 여는 뷰. 통합 뷰 3개는 V202611171000_03에서 더했다
		assertThat(List.of("v_operational_readiness", "v_analysis_identity", "v_current_recommendation_detail",
			"v_be3_eligibility_rule", "v_be3_evaluation_criterion", "v_be3_requirement")).containsAll(views);
	}

	private static Path grantsFile() {
		for (Path candidate : List.of(Path.of("../../infra/prod/after-migration-grants.sql"), Path.of("infra/prod/after-migration-grants.sql")))
			if (Files.exists(candidate)) return candidate;
		throw new IllegalStateException("after-migration-grants.sql not found");
	}

	private static Set<String> arrayItems(String sql, String name) {
		Matcher block = Pattern.compile(name + "\\s+CONSTANT\\s+text\\[\\]\\s*:=\\s*ARRAY\\[(.*?)\\];", Pattern.DOTALL).matcher(sql);
		if (!block.find()) throw new IllegalStateException(name + " not found");
		Set<String> items = new LinkedHashSet<>();
		Matcher item = Pattern.compile("'([a-z0-9_]+)'").matcher(block.group(1));
		while (item.find()) items.add(item.group(1));
		return items;
	}

	private boolean table(String name, String privilege) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT has_table_privilege(?, to_regclass(current_schema()||'.'||?), ?)",
			Boolean.class, ROLE, name, privilege));
	}

	/** 같은 이름의 모든 overload를 실행할 수 있어야 한다. */
	private boolean executableOverloads(String function) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT count(*) > 0 AND bool_and(has_function_privilege(?, p.oid, 'EXECUTE'))
			FROM pg_proc p WHERE p.pronamespace = current_schema()::regnamespace AND p.proname = ?""", Boolean.class, ROLE, function));
	}

	private boolean anyExecutable(String function) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT coalesce(bool_or(has_function_privilege(?, p.oid, 'EXECUTE')), false)
			FROM pg_proc p WHERE p.pronamespace = current_schema()::regnamespace AND p.proname = ?""", Boolean.class, ROLE, function));
	}
}
