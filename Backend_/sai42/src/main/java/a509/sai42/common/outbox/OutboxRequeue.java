package a509.sai42.common.outbox;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * FAILED outbox 행을 다시 발송 대기로 되돌린다(운영 재처리, service-rules 138·139). attempt_count는 0으로 되돌리고
 * last_error는 남긴다(무엇 때문에 실패했는지 보존). 다음 발송 주기에 공통 발송기가 다시 가져간다.
 * 호출하는 쪽 트랜잭션 안에서 실행한다(감사 기록과 같은 트랜잭션).
 */
@Repository
public class OutboxRequeue {

	private final JdbcTemplate jdbcTemplate;

	OutboxRequeue(JdbcTemplate jdbcTemplate) {
		this.jdbcTemplate = jdbcTemplate;
	}

	/**
	 * @param table outbox 테이블 이름(고정 값, 사용자 입력 금지)
	 * @return 되돌렸으면 이전 상태. 없거나 FAILED가 아니면 빈 값
	 */
	public Optional<Requeued> requeueFailed(String table, UUID id) {
		String name = OutboxDispatcher.requireTableName(table);
		return jdbcTemplate.query("""
				WITH target AS (
				    SELECT id, attempt_count FROM %1$s WHERE id = ? AND delivery_status = 'FAILED' FOR UPDATE
				)
				UPDATE %1$s AS outbox
				SET delivery_status = 'QUEUED', attempt_count = 0, next_retry_at = NULL
				FROM target
				WHERE outbox.id = target.id
				RETURNING outbox.company_id, target.attempt_count AS previous_attempt_count, outbox.last_error
				""".formatted(name),
			(rs, rowNum) -> new Requeued(rs.getObject("company_id", UUID.class), rs.getInt("previous_attempt_count"),
				rs.getString("last_error")), id).stream().findFirst();
	}

	/**
	 * @param previousAttemptCount 되돌리기 전 시도 횟수
	 * @param lastError            남겨 둔 마지막 오류
	 */
	public record Requeued(UUID companyId, int previousAttemptCount, String lastError) {
	}
}
