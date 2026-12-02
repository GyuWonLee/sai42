package a509.sai42.analysis.llm.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * BE3 LLM 원장 전용 자동 커밋 연결(인프라 확정 11-11). 운영 값은 환경변수로만 받는다.
 * <ul>
 *   <li>worker: {@code BE3_LLM_WORKER_JDBC_URL}·{@code _USERNAME}·{@code _PASSWORD}, 역할 {@code sai42_be3_llm_worker}, 풀 2</li>
 *   <li>recovery: {@code BE3_LLM_RECOVERY_*}, 역할 {@code sai42_be3_llm_recovery}, 풀 1</li>
 *   <li>cost-approval: {@code BE3_LLM_COST_APPROVAL_*}, 역할 {@code sai42_be3_llm_cost_approval}, 풀 1</li>
 * </ul>
 * 연결은 해당 기능 스위치가 켜질 때만 만든다. 꺼져 있으면 값이 비어 있어도 앱에 영향이 없다.
 */
@ConfigurationProperties("sai42.analysis.ledger")
public record Be3LedgerConnectionProperties(Connection worker, Connection recovery, Connection costApproval) {

	/** @param maxPoolSize 최대 풀 크기. 비우면 연결별 기본값(2/1/1) */
	public record Connection(String jdbcUrl, String username, String password, Integer maxPoolSize) {
	}
}
