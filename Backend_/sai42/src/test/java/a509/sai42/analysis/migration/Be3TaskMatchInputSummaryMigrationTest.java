package a509.sai42.analysis.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import a509.sai42.analysis.result.ResultSummaryJsonFactory;
import a509.sai42.analysis.taskfit.TaskFitAssessmentStage;

/**
 * V202611122300_03: 101 result_summary_json의 선택 키 task_match_input(9.6 요청 크기 처리 기록). 기존 문서는 그대로 통과하고,
 * 줄인 기록만 받으며 모양·수 관계가 틀리면 거절한다. 앱 팩토리가 만든 문서가 DB 검사를 통과하는지도 본다.
 */
@Testcontainers
class Be3TaskMatchInputSummaryMigrationTest {
	@Container static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");

	@BeforeAll static void migrate() throws Exception {
		try (var c = connect(); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
			s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT,INSERT,UPDATE,DELETE ON TABLES TO sai42_app");
			s.execute("ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT EXECUTE ON FUNCTIONS TO sai42_app");
		}
		var flyway = Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()).locations("classpath:db/migration").load();
		flyway.migrate();
		flyway.validate();
	}

	static Connection connect() throws SQLException { return DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()); }

	static boolean check(String doc) throws SQLException {
		try (var c = connect(); var s = c.prepareStatement("SELECT fn_check_result_summary_json(?::jsonb)")) {
			s.setString(1, doc);
			try (var r = s.executeQuery()) { r.next(); return r.getBoolean(1); }
		}
	}

	static final Map<String, Object> SORTING = new java.util.LinkedHashMap<>(Map.of("task_fit_score", 0.5, "eligibility_confirmation_ratio", 1,
		"effective_deadline_at", "2026-12-01T00:00:00Z"));

	static String doc(String limit) {
		String base = new ResultSummaryJsonFactory().create(List.of(), List.of(), List.of(), SORTING, false, false, Map.of());
		return limit == null ? base : base.substring(0, base.length() - 1) + ",\"task_match_input\":" + limit + "}";
	}

	static String limit(Object total, Object sent, Object shortened) {
		return "{\"rule_version\":\"task-match-input-budget-v1\",\"total_projects\":" + total + ",\"sent_projects\":" + sent
			+ ",\"shortened_projects\":" + shortened + "}";
	}

	@Test void 기존_문서와_팩토리가_만든_기록은_통과한다() throws Exception {
		assertThat(check(doc(null))).isTrue();
		var factory = new ResultSummaryJsonFactory();
		String shortened = factory.create(List.of(), List.of(), List.of(), SORTING, false, false, Map.of(),
			new TaskFitAssessmentStage.InputLimit("task-match-input-budget-v1", 500, 500, 500));
		String excluded = factory.create(List.of(), List.of(), List.of(), SORTING, false, false, Map.of(),
			new TaskFitAssessmentStage.InputLimit("task-match-input-budget-v1", 600, 410, 410));
		assertThat(check(shortened)).isTrue();
		assertThat(check(excluded)).isTrue();
	}

	@Test void 모양이나_수_관계가_틀리면_거절한다() throws Exception {
		assertThat(check(doc(limit(10, 10, 0)))).as("줄이지 않았으면 키가 없어야 한다").isFalse();
		assertThat(check(doc(limit(10, 11, 0)))).as("보낸 수 > 전체").isFalse();
		assertThat(check(doc(limit(10, 5, 6)))).as("축약 수 > 보낸 수").isFalse();
		assertThat(check(doc(limit(10, -1, 0)))).isFalse();
		assertThat(check(doc(limit(10, 5.5, 0)))).isFalse();
		assertThat(check(doc(limit("\"10\"", 5, 0)))).isFalse();
		assertThat(check(doc("{\"rule_version\":\"v1\",\"total_projects\":10,\"sent_projects\":5}"))).as("칸 누락").isFalse();
		assertThat(check(doc(limit(10, 5, 0).replace("}", ",\"extra\":1}")))).as("모르는 칸").isFalse();
		assertThat(check(doc(limit(10, 5, 0).replace("task-match-input-budget-v1", "BAD VERSION")))).isFalse();
		assertThat(check(doc("[]"))).isFalse();
	}

	@Test void 키가_아닌_다른_최상위_칸은_여전히_거절한다() throws Exception {
		String base = doc(null);
		assertThat(check(base.substring(0, base.length() - 1) + ",\"other\":1}")).isFalse();
	}
}
