package a509.sai42.analysis.llm.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import a509.sai42.analysis.worker.AnalysisItemRecoveryRepository;

/**
 * 원장 전용 연결(인프라 확정 11-11): 확정된 역할 이름·환경변수 접두어로 연결을 만들고, 원장 설정기가 연 권한만 갖는 별도 LOGIN으로
 * 접속하는지 실제 PostgreSQL 16에서 확인한다. 공용 시험 DB의 원장 설정을 바꾸지 않도록 자체 컨테이너를 쓴다.
 */
@Testcontainers
class Be3LedgerConnectionTest {

	@Container
	static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");

	static JdbcTemplate owner;

	@BeforeAll
	static void migrate() throws Exception {
		try (Connection c = DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
		}
		Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()).locations("classpath:db/migration").load().migrate();
		owner = new JdbcTemplate(new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword()));
		for (var kind : Be3LedgerConnection.Kind.values()) {
			owner.execute("CREATE ROLE " + kind.role() + " LOGIN PASSWORD 'ledger-test'");
		}
		owner.queryForList("""
			SELECT sp_configure_be3_llm_runtime_roles(?::name,?::name,?::name,
			    (SELECT jsonb_object_agg(stage,jsonb_build_object('requestMaxBytes',4096,'responseMaxBytes',4096))
			     FROM unnest(ARRAY['EXTRACTION','EVIDENCE_SELECTION','CLASSIFICATION','PLAN','SCORING']) AS stages(stage)))""",
			Be3LedgerConnection.Kind.WORKER.role(), Be3LedgerConnection.Kind.RECOVERY.role(), Be3LedgerConnection.Kind.COST_APPROVAL.role());
		owner.queryForList("SELECT sp_configure_be3_item_recovery_role(?::name)", Be3LedgerConnection.Kind.RECOVERY.role());
	}

	static Be3LedgerConnectionProperties.Connection props(Be3LedgerConnection.Kind kind) {
		return new Be3LedgerConnectionProperties.Connection(DB.getJdbcUrl(), kind.role(), "ledger-test", null);
	}

	@Test
	void 연결마다_확정된_역할로_자동_커밋_접속하고_자기_원장_권한만_갖는다() throws Exception {
		try (var worker = Be3LedgerConnection.open(Be3LedgerConnection.Kind.WORKER, props(Be3LedgerConnection.Kind.WORKER));
			 var recovery = Be3LedgerConnection.open(Be3LedgerConnection.Kind.RECOVERY, props(Be3LedgerConnection.Kind.RECOVERY));
			 var cost = Be3LedgerConnection.open(Be3LedgerConnection.Kind.COST_APPROVAL, props(Be3LedgerConnection.Kind.COST_APPROVAL))) {
			for (var connection : java.util.List.of(worker, recovery, cost)) {
				try (Connection c = connection.jdbc().getDataSource().getConnection()) {
					assertThat(c.getAutoCommit()).as(connection.kind() + " autoCommit").isTrue();
				}
				assertThat(connection.jdbc().queryForObject("SELECT session_user::text", String.class)).isEqualTo(connection.kind().role());
			}
			// 계획 등록은 worker만, 호출 기록 함수는 세 역할 모두(함수 안에서 역할별 동작을 가른다)
			assertThat(executable(worker, "sp_be3_llm_register_plan(uuid,jsonb,text,jsonb,text)")).isTrue();
			assertThat(executable(recovery, "sp_be3_llm_register_plan(uuid,jsonb,text,jsonb,text)")).isFalse();
			assertThat(executable(cost, "sp_be3_llm_register_plan(uuid,jsonb,text,jsonb,text)")).isFalse();
			for (var connection : java.util.List.of(worker, recovery, cost))
				assertThat(executable(connection, "sp_be3_llm_record_call(uuid,integer,text,jsonb)")).as(connection.kind().toString()).isTrue();
			// 앱용 BE3 함수(최종화)는 어느 원장 역할도 실행할 수 없다
			assertThat(executable(worker, "sp_finalize_analysis(uuid,uuid,uuid,text)")).isFalse();
			// 원장 본문은 어느 연결도 직접 읽거나 쓸 수 없다(함수로만)
			assertThatThrownBy(() -> worker.jdbc().queryForList("SELECT request_body FROM analysis_llm_ledger LIMIT 1")).hasStackTraceContaining("permission denied");
			assertThatThrownBy(() -> worker.jdbc().update("DELETE FROM analysis_llm_ledger")).hasStackTraceContaining("permission denied");
			// 재큐잉은 복구 연결만
			String requeue = "SELECT has_function_privilege(session_user,'sp_be3_requeue_expired_analysis_item(uuid,integer,integer,integer,integer)','EXECUTE')";
			assertThat(recovery.jdbc().queryForObject(requeue, Boolean.class)).isTrue();
			assertThat(worker.jdbc().queryForObject(requeue, Boolean.class)).isFalse();
			// 복구 저장소가 복구 연결의 권한만으로 후보를 조회한다
			assertThat(new AnalysisItemRecoveryRepository(recovery.named()).expired(10, 300)).isEmpty();
		}
	}

	@Test
	void 값이_비었거나_역할이_다르거나_풀_크기가_범위를_벗어나면_켤_때_실패한다() {
		assertThatThrownBy(() -> Be3LedgerConnection.config(Be3LedgerConnection.Kind.WORKER, null))
			.hasMessageContaining("BE3_LLM_WORKER_JDBC_URL").hasMessageContaining("BE3_LLM_WORKER_USERNAME").hasMessageContaining("BE3_LLM_WORKER_PASSWORD");
		assertThatThrownBy(() -> Be3LedgerConnection.config(Be3LedgerConnection.Kind.RECOVERY,
			new Be3LedgerConnectionProperties.Connection("jdbc:postgresql://db/sai42", "sai42_be3_llm_recovery", " ", null)))
			.hasMessageContaining("BE3_LLM_RECOVERY_PASSWORD");
		assertThatThrownBy(() -> Be3LedgerConnection.config(Be3LedgerConnection.Kind.WORKER,
			new Be3LedgerConnectionProperties.Connection("jdbc:postgresql://db/sai42", "sai42_app", "x", null)))
			.hasMessageContaining("must be the role sai42_be3_llm_worker");
		assertThatThrownBy(() -> Be3LedgerConnection.config(Be3LedgerConnection.Kind.WORKER,
			new Be3LedgerConnectionProperties.Connection("jdbc:postgresql://db/sai42", "sai42_be3_llm_worker", "x", 9)))
			.hasMessageContaining("pool size");
		var worker = Be3LedgerConnection.config(Be3LedgerConnection.Kind.WORKER,
			new Be3LedgerConnectionProperties.Connection("jdbc:postgresql://db/sai42", "sai42_be3_llm_worker", "x", null));
		assertThat(worker.isAutoCommit()).isTrue();
		assertThat(worker.getMaximumPoolSize()).isEqualTo(2);
		assertThat(Be3LedgerConnection.config(Be3LedgerConnection.Kind.COST_APPROVAL,
			new Be3LedgerConnectionProperties.Connection("jdbc:postgresql://db/sai42", "sai42_be3_llm_cost_approval", "x", null)).getMaximumPoolSize()).isEqualTo(1);
	}

	private static boolean executable(Be3LedgerConnection connection, String signature) {
		return Boolean.TRUE.equals(connection.jdbc().queryForObject("SELECT has_function_privilege(session_user, ?::regprocedure, 'EXECUTE')",
			Boolean.class, signature));
	}
}
