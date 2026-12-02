package a509.sai42.analysis.llm.config;

import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * BE3 LLM 원장 전용 자동 커밋 연결 하나(인프라 확정 11-11). 앱 기본 연결과 따로 둔다: 유료 호출 기록이 업무 트랜잭션 롤백에
 * 휩쓸리지 않게 하고, 원장 설정기가 연 권한만 가진 별도 LOGIN 역할로 접속한다.
 * <p>
 * {@code DataSource}·{@code JdbcTemplate} 빈으로 등록하지 않는다. 같은 타입 빈이 있으면 스프링 부트의 기본 연결 자동 설정이
 * 물러나 앱 기본 연결이 사라질 수 있어서, 이 묶음 타입으로만 노출한다.
 */
public final class Be3LedgerConnection implements AutoCloseable {

	/** 연결 종류. 역할 이름·환경변수 접두어·기본 풀 크기는 인프라 확정값이다. */
	public enum Kind {
		WORKER("BE3_LLM_WORKER_", "sai42_be3_llm_worker", 2),
		RECOVERY("BE3_LLM_RECOVERY_", "sai42_be3_llm_recovery", 1),
		COST_APPROVAL("BE3_LLM_COST_APPROVAL_", "sai42_be3_llm_cost_approval", 1);

		private final String envPrefix;
		private final String role;
		private final int defaultPoolSize;

		Kind(String envPrefix, String role, int defaultPoolSize) {
			this.envPrefix = envPrefix;
			this.role = role;
			this.defaultPoolSize = defaultPoolSize;
		}

		public String envPrefix() { return envPrefix; }
		public String role() { return role; }
		public int defaultPoolSize() { return defaultPoolSize; }
	}

	private final Kind kind;
	private final HikariDataSource dataSource;
	private final JdbcTemplate jdbc;
	private final NamedParameterJdbcTemplate named;

	private Be3LedgerConnection(Kind kind, HikariDataSource dataSource) {
		this.kind = kind;
		this.dataSource = dataSource;
		this.jdbc = new JdbcTemplate(dataSource);
		this.named = new NamedParameterJdbcTemplate(jdbc);
	}

	/**
	 * 설정값을 검사하고 풀을 만든다. 풀은 첫 사용 때 접속한다(기동 순서와 무관하게 만들 수 있게).
	 * @throws IllegalStateException 값이 비었거나 사용자 이름이 확정된 역할과 다르거나 풀 크기가 범위를 벗어남
	 */
	public static Be3LedgerConnection open(Kind kind, Be3LedgerConnectionProperties.Connection properties) {
		return new Be3LedgerConnection(kind, new HikariDataSource(config(kind, properties)));
	}

	/** 검사를 통과한 풀 설정(시험에서 접속 없이 확인하는 용도). */
	static HikariConfig config(Kind kind, Be3LedgerConnectionProperties.Connection properties) {
		List<String> missing = new ArrayList<>();
		if (properties == null || blank(properties.jdbcUrl())) missing.add(kind.envPrefix() + "JDBC_URL");
		if (properties == null || blank(properties.username())) missing.add(kind.envPrefix() + "USERNAME");
		if (properties == null || blank(properties.password())) missing.add(kind.envPrefix() + "PASSWORD");
		if (!missing.isEmpty()) {
			throw new IllegalStateException("BE3 LLM ledger " + kind + " connection requires " + String.join(", ", missing));
		}
		if (!kind.role().equals(properties.username())) {
			throw new IllegalStateException(kind.envPrefix() + "USERNAME must be the role " + kind.role());
		}
		int poolSize = properties.maxPoolSize() == null ? kind.defaultPoolSize() : properties.maxPoolSize();
		if (poolSize < 1 || poolSize > 4) {
			throw new IllegalStateException("BE3 LLM ledger " + kind + " pool size must be 1..4");
		}
		HikariConfig config = new HikariConfig();
		config.setPoolName("be3-ledger-" + kind.name().toLowerCase().replace('_', '-'));
		config.setJdbcUrl(properties.jdbcUrl());
		config.setUsername(properties.username());
		config.setPassword(properties.password());
		config.setAutoCommit(true);
		config.setMaximumPoolSize(poolSize);
		config.setMinimumIdle(0);
		config.setInitializationFailTimeout(-1);
		return config;
	}

	private static boolean blank(String value) {
		return value == null || value.isBlank();
	}

	public Kind kind() { return kind; }
	public JdbcTemplate jdbc() { return jdbc; }
	public NamedParameterJdbcTemplate named() { return named; }

	@Override
	public void close() {
		dataSource.close();
	}
}
