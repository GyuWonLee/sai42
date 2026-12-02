package a509.sai42.analysis.worker;

import java.util.Map;
import java.util.Objects;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;

/**
 * 작업 항목(111 item)의 실패·보류 종료와 점유 해제(체크리스트 §2). DB 전이 규칙상 PROCESSING에서 되돌리는 재큐잉은 없으므로
 * 보류도 이 항목에서는 FAILED 종료(사유 코드 보존)로 끝나고, 입력이 준비되면 새 접수(READY·채택 변경 등)가 새 항목을 만든다.
 * <ul>
 *   <li>같은 점유 세대만 바꾼다(PROCESSING·attempt_count 일치). 다른 세대가 이미 끝냈으면 아무것도 바꾸지 않는다.</li>
 *   <li>항목을 먼저 닫고, 같은 TX에서 그 항목의 아직 끝나지 않은 101 초안을 FAILED로 둔다. 작업(111) 집계는 트리거가 맞춘다.</li>
 *   <li>결과가 커밋된 뒤의 최종화 실패는 여기서 닫지 않는다(최종화 복구가 저장 결과를 다시 쓴다).</li>
 * </ul>
 */
@Repository
public class AnalysisItemOutcomeRepository {

	/**
	 * @param code    오류 코드(대문자·숫자·밑줄, 64자 이하). 원문·근거 내용은 넣지 않는다
	 * @param message 운영 확인용 짧은 설명(500자 이하)
	 */
	public record Failure(String code, String message) {
		public Failure {
			if (code == null || !code.matches("[A-Z][A-Z0-9_]{0,63}")) throw new IllegalArgumentException("Invalid failure code");
			message = message == null ? null : message.length() > 500 ? message.substring(0, 500) : message;
		}
	}

	private final NamedParameterJdbcTemplate jdbc;

	public AnalysisItemOutcomeRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 9.6 후처리 대기(11-11 9.6 후처리 복구 설계 §2-2): 이 점유 세대의 항목을 닫지 않고 {@code delaySeconds} 뒤 다시 대기열에 올린다.
	 * 101 초안(RUNNING)은 그대로 둬 다음 점유가 같은 고정 값으로 이어 쓰고 원장 보관 결과를 재사용한다(만료 재큐잉과 같은 방식).
	 * 사유는 {@code error_code}·{@code error_message}에 남긴다(다시 점유돼 끝나면 덮인다).
	 * <p>항목 가드는 PROCESSING → QUEUED를 표 소유자에게만 허용하므로 직접 UPDATE하지 않고 소유자 함수
	 * {@code sp_be3_postpone_analysis_item}(V202611111910_03)을 부른다. 함수가 점유 세대·토큰·기대 재시도 횟수와
	 * "검증 전에 멈춘 9.6 보관 응답이 있는지"를 잠금 아래에서 다시 확인하고 재시도 횟수를 1 올린다.
	 * @param expectedRetries {@link #postprocessRetries}로 읽은 값(그 사이 바뀌었으면 STALE)
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Postponed postpone(Claim claim, int expectedRetries, long delaySeconds, Failure reason) {
		Objects.requireNonNull(claim);
		Objects.requireNonNull(reason);
		if (delaySeconds < 1 || delaySeconds > 86_400) throw new IllegalArgumentException("Retry delay outside 1..86400 seconds");
		String result = jdbc.queryForObject("""
			SELECT sp_be3_postpone_analysis_item(:item, :attempt, CAST(:token AS uuid), :retries, :delay, :code, CAST(:message AS text))
			""", new MapSqlParameterSource(Map.of("item", claim.itemId(), "attempt", claim.attempt(), "retries", expectedRetries,
			"delay", (int) delaySeconds, "code", reason.code())).addValue("token", claim.claimToken()).addValue("message", reason.message()),
			String.class);
		return Postponed.valueOf(result);
	}

	/**
	 * 9.6 후처리 인증 실패(401·403) 뒤 운영자 재개 대기(11-11): 항목을 닫지 않고 QUEUED·재시도 시각 무한대로 둔다.
	 * 워커는 자동으로 점유하지 않고, 운영자가 인증을 고친 뒤 소유자 함수 {@code sp_be3_release_operator_held_analysis_item}으로 풀면
	 * 다음 점유가 같은 원장 시도의 보관 응답으로 검증을 재개한다. 조건 확인은 {@link #postpone}과 같다(V202611121010_03).
	 * @return HELD면 대기로 둔 것. 그 밖(STALE·NOT_PENDING·NOT_FOUND)은 아무것도 바꾸지 않았다
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Postponed holdForOperator(Claim claim, Failure reason) {
		Objects.requireNonNull(claim);
		Objects.requireNonNull(reason);
		String result = jdbc.queryForObject("""
			SELECT sp_be3_hold_analysis_item_for_operator(:item, :attempt, CAST(:token AS uuid), :code, CAST(:message AS text))
			""", new MapSqlParameterSource(Map.of("item", claim.itemId(), "attempt", claim.attempt(), "code", reason.code()))
			.addValue("token", claim.claimToken()).addValue("message", reason.message()), String.class);
		return Postponed.valueOf(result);
	}

	/** {@link #postpone}·{@link #holdForOperator} 결과. POSTPONED·HELD만 다시 대기열에 둔 것이고 나머지는 아무것도 바꾸지 않았다. */
	public enum Postponed {
		POSTPONED,
		/** 운영자 재개 대기로 뒀다(자동 점유 안 됨) */
		HELD,
		/** 다른 세대가 가져갔거나 이미 끝났거나 재시도 횟수가 바뀌었다 */
		STALE,
		/** 검증 전에 멈춘 9.6 보관 응답이 없다(이어 갈 것이 없음) */
		NOT_PENDING,
		NOT_FOUND
	}

	/**
	 * 이 점유 세대가 지금까지 후처리 대기로 다시 올린 횟수({@code postprocess_retry_count}). 항목 점유 세대와 따로 센다
	 * (점유 만료 재큐잉은 이 값을 올리지 않는다). 이 세대의 처리 중 항목이 아니면 empty.
	 */
	public java.util.OptionalInt postprocessRetries(Claim claim) {
		var rows = jdbc.queryForList("""
			SELECT postprocess_retry_count FROM analysis_job_items
			WHERE id = :item AND item_status = 'PROCESSING' AND attempt_count = :attempt
			""", Map.of("item", claim.itemId(), "attempt", claim.attempt()), Integer.class);
		return rows.isEmpty() ? java.util.OptionalInt.empty() : java.util.OptionalInt.of(rows.getFirst());
	}

	/**
	 * @return 이 점유 세대의 항목을 닫았으면 true. 이미 다른 세대가 끝냈거나 상태가 다르면 false(아무것도 바꾸지 않음)
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean fail(Claim claim, Failure failure) {
		Objects.requireNonNull(claim);
		Objects.requireNonNull(failure);
		MapSqlParameterSource p = new MapSqlParameterSource(Map.of("item", claim.itemId(), "attempt", claim.attempt(),
			"code", failure.code())).addValue("message", failure.message());
		int items = jdbc.update("""
			UPDATE analysis_job_items SET item_status = 'FAILED', completed_at = GREATEST(CURRENT_TIMESTAMP, started_at),
			    error_code = :code, error_message = :message, next_retry_at = NULL, updated_at = CURRENT_TIMESTAMP
			WHERE id = :item AND item_status = 'PROCESSING' AND attempt_count = :attempt
			""", p);
		if (items == 0) {
			return false;
		}
		jdbc.update("""
			UPDATE company_opportunity_analyses SET analysis_status = 'FAILED', error_code = :code, error_message = :message,
			    completed_at = GREATEST(CURRENT_TIMESTAMP, COALESCE(started_at, CURRENT_TIMESTAMP))
			WHERE analysis_job_item_id = :item AND analysis_status IN ('PENDING', 'RUNNING')
			""", p);
		return true;
	}
}
