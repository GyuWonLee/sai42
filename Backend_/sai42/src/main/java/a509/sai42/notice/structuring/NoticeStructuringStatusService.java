package a509.sai42.notice.structuring;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;

/**
 * 운영자용 공고 구조화 실행기 현황(읽기 전용). 실행기를 켠 뒤 DB에 직접 붙지 않고 "잘 돌고 있는지"를 보기 위한 조회다
 * (실행기 켜기 절차서 3장 관찰 조회와 같은 기준).
 *
 * <ul>
 *   <li>스위치·준비: 실행기·자동 승인·본문 정리 스위치 값, 159 기록 함수 실행 권한({@link NoticeStructuringCallStore#writable()}).
 *       AI 스펙 조회처럼 외부를 부르는 확인은 하지 않는다.</li>
 *   <li>보류: 아직 채택되지 않은 최신 확정 공고 버전의 보류 사유별 건수({@link NoticeStructuringHoldQuery#counts()}).</li>
 *   <li>기간(최근 {@code hours}시간): 구조화 시도 상태별 건수, 실패 사유 상위 10개(사유는 ':' 앞까지 묶음), 159 호출 종류·상태별
 *       건수와 MODEL 토큰 합계, 새로 채택한 공고 버전 수.</li>
 *   <li>시도 한도에 세는지·유료 호출인지는 DB 판정 함수({@code fn_be2_structuring_attempt_counted}·{@code fn_be2_structuring_call_paid})를
 *       그대로 쓴다.</li>
 * </ul>
 * 권한: 서비스 운영자({@link MembershipQueryService#requireOperator}).
 */
@Service
public class NoticeStructuringStatusService {

	static final int DEFAULT_HOURS = 24;
	static final int MAX_HOURS = 24 * 30;

	/**
	 * @param executorEnabled    실행기 스위치(NOTICE_STRUCTURING_EXECUTOR_ENABLED)
	 * @param autoApproveEnabled 자동 승인 스위치(NOTICE_REVIEW_AUTO_APPROVE_ENABLED)
	 * @param callPurgeEnabled   159 본문 정리 스위치(NOTICE_STRUCTURING_CALL_PURGE_ENABLED)
	 * @param ledgerWritable     DB 연결 역할이 159 기록 함수를 실행할 수 있는지(false면 실행기는 새 시도를 시작하지 않는다)
	 */
	public record Readiness(boolean executorEnabled, boolean autoApproveEnabled, boolean callPurgeEnabled, boolean ledgerWritable) {
	}

	/** @param count 건수 */
	public record Count(String key, long count) {
	}

	/**
	 * @param calls        159 호출 "종류:상태"별 건수
	 * @param paidModels   유료로 보는 MODEL 호출 수(DB 판정 함수 기준)
	 * @param inputTokens  MODEL 응답 usage 입력 토큰 합계(없으면 0)
	 * @param outputTokens MODEL 응답 usage 출력 토큰 합계
	 */
	public record Calls(List<Count> calls, long paidModels, long inputTokens, long outputTokens) {
	}

	/**
	 * @param attempts          시도 상태별 건수
	 * @param uncountedAttempts 그중 시도 한도에 세지 않는 시도 수(공고와 무관한 일시 장애)
	 * @param failureReasons    실패·취소 사유 상위 10개
	 * @param adoptedVersions   기간 안에 처음 채택된 공고 버전 수
	 */
	public record Window(Instant from, Instant to, List<Count> attempts, long uncountedAttempts, List<Count> failureReasons,
						 Calls calls, long adoptedVersions) {
	}

	public record Status(Readiness readiness, Map<String, Integer> holds, Window window) {
	}

	private final MembershipQueryService memberships;
	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeStructuringHoldQuery holds;
	private final NoticeStructuringCallStore calls;
	private final Clock clock;
	private final boolean executorEnabled;
	private final boolean autoApproveEnabled;
	private final boolean callPurgeEnabled;

	public NoticeStructuringStatusService(MembershipQueryService memberships, NamedParameterJdbcTemplate jdbc,
		NoticeStructuringHoldQuery holds, NoticeStructuringCallStore calls, Clock clock,
		@Value("${sai42.notice.structuring.executor.enabled:false}") boolean executorEnabled,
		@Value("${sai42.notice.review.auto-approve.enabled:false}") boolean autoApproveEnabled,
		@Value("${sai42.notice.structuring.call-purge.enabled:false}") boolean callPurgeEnabled) {
		this.memberships = memberships;
		this.jdbc = jdbc;
		this.holds = holds;
		this.calls = calls;
		this.clock = clock;
		this.executorEnabled = executorEnabled;
		this.autoApproveEnabled = autoApproveEnabled;
		this.callPurgeEnabled = callPurgeEnabled;
	}

	/** @param hours 최근 몇 시간(기본 24, 1~720) */
	@Transactional(readOnly = true)
	public Status status(UUID operatorId, Integer hours) {
		memberships.requireOperator(operatorId);
		int h = hours == null ? DEFAULT_HOURS : hours;
		if (h < 1 || h > MAX_HOURS) {
			throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, "hours는 1~" + MAX_HOURS + "이어야 합니다.");
		}
		Instant to = clock.instant();
		Instant from = to.minus(Duration.ofHours(h));
		MapSqlParameterSource window = new MapSqlParameterSource("from", java.sql.Timestamp.from(from))
			.addValue("to", java.sql.Timestamp.from(to));
		String attempt = """
			a.event_type = 'PROCESSING' AND a.run_type = 'NOTICE_STRUCTURING' AND a.document_id IS NULL
			AND a.created_at >= :from AND a.created_at < :to""";

		List<Count> attempts = counts("SELECT a.run_status AS k, count(*) AS n FROM processing_run a WHERE " + attempt
			+ " GROUP BY 1 ORDER BY 2 DESC, 1", window);
		Long uncounted = jdbc.queryForObject("SELECT count(*) FROM processing_run a WHERE " + attempt
			+ " AND NOT fn_be2_structuring_attempt_counted(a.id, a.run_status, a.error_code)", window, Long.class);
		List<Count> reasons = counts("""
			SELECT split_part(coalesce(a.error_code, a.run_status), ':', 1) AS k, count(*) AS n FROM processing_run a
			WHERE %s AND a.run_status IN ('FAILED', 'CANCELLED') GROUP BY 1 ORDER BY 2 DESC, 1 LIMIT 10""".formatted(attempt), window);

		String call = "c.created_at >= :from AND c.created_at < :to";
		List<Count> callCounts = counts("SELECT c.call_kind || ':' || c.call_status AS k, count(*) AS n FROM notice_structuring_call c WHERE "
			+ call + " GROUP BY 1 ORDER BY 1", window);
		Map<String, Object> model = jdbc.queryForMap("""
			SELECT count(*) FILTER (WHERE fn_be2_structuring_call_paid(c.call_status, c.error_code)) AS paid,
			       coalesce(sum(c.input_tokens), 0) AS input_tokens, coalesce(sum(c.output_tokens), 0) AS output_tokens
			FROM notice_structuring_call c WHERE c.call_kind = 'MODEL'""" + " AND " + call, window);
		Long adopted = jdbc.queryForObject("""
			SELECT count(*) FROM notice_adoption_pointer_history h
			WHERE h.pointer_seq = 1 AND h.adopted_at >= :from AND h.adopted_at < :to""", window, Long.class);

		Readiness readiness = new Readiness(executorEnabled, autoApproveEnabled, callPurgeEnabled, calls.writable());
		Calls callSummary = new Calls(callCounts, ((Number) model.get("paid")).longValue(),
			((Number) model.get("input_tokens")).longValue(), ((Number) model.get("output_tokens")).longValue());
		return new Status(readiness, holds.counts(), new Window(from, to, attempts, uncounted == null ? 0 : uncounted, reasons,
			callSummary, adopted == null ? 0 : adopted));
	}

	private List<Count> counts(String sql, MapSqlParameterSource params) {
		List<Count> result = new ArrayList<>();
		jdbc.query(sql, params, rs -> {
			result.add(new Count(rs.getString("k"), rs.getLong("n")));
		});
		return result;
	}

}
