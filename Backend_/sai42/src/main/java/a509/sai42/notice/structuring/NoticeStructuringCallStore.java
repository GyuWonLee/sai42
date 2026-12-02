package a509.sai42.notice.structuring;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 구조화 호출 기록(ERD 159 {@code notice_structuring_call}) 저장소. 쓰기는 DB 함수({@code fn_be2_*_structuring_call})로만 한다.
 *
 * <p>BE3 11-10 회신 순서: 송신 전 기록(PREPARED → SENDING)을 <b>커밋</b> → HTTP → 결과를 새 짧은 트랜잭션으로 커밋.
 * 그래서 이 저장소의 메서드는 트랜잭션을 열지 않고 호출마다 바로 커밋된다(자동 커밋). 호출하는 쪽도 HTTP 동안 바깥 트랜잭션·잠금을
 * 잡고 있으면 안 된다({@link #requireNoActiveTransaction()}).</p>
 */
@Component
public class NoticeStructuringCallStore {

	/** 응답 보관 상한(BE3 11-10 동의: 16 MiB). 넘으면 잘라 보관하고 complete false로 실패 처리. */
	public static final int RESPONSE_MAX_BYTES = 16 * 1024 * 1024;
	/** AI 후처리 요청 상한(요청 본문은 보관하지 않고 SHA만 남김). */
	public static final int AI_POSTPROCESS_REQUEST_MAX_BYTES = 16 * 1024 * 1024;

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeStructuringCallStore(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 실행기 진입 검사: 호출 구간에 바깥 트랜잭션이 있으면 안 된다(BE3 11-10 3번, 커넥션 두 개 대기 방지). */
	public static void requireNoActiveTransaction() {
		if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("구조화 호출 구간은 바깥 트랜잭션 없이 실행해야 합니다");
		}
	}

	/**
	 * 시도 임대를 잡는다. PROCESSING이고 임대가 없거나 만료된 시도만.
	 *
	 * @return 새 임대 토큰. 잡지 못하면 null
	 */
	public UUID lease(UUID runId, Duration ttl, Instant now) {
		UUID token = UUID.randomUUID();
		int updated = jdbc.update("""
			UPDATE processing_run SET lease_token = :token, lease_expires_at = :until
			WHERE id = :run AND event_type = 'PROCESSING' AND run_type = 'NOTICE_STRUCTURING' AND document_id IS NULL
			  AND run_status = 'PROCESSING' AND (lease_expires_at IS NULL OR lease_expires_at <= :now)
			""", new MapSqlParameterSource("token", token).addValue("until", Timestamp.from(now.plus(ttl)))
			.addValue("run", runId).addValue("now", Timestamp.from(now)));
		return updated == 1 ? token : null;
	}

	/** 실행기가 호출 기록에 쓰는 함수(권한 확인 대상). */
	static final java.util.List<String> WRITE_FUNCTIONS = java.util.List.of(
		"fn_be2_prepare_structuring_call(uuid,uuid,text,text,text,text,bytea,text,integer,integer)",
		"fn_be2_mark_structuring_call_sending(uuid,uuid)",
		"fn_be2_close_structuring_call_not_sent(uuid,uuid,text)",
		"fn_be2_record_structuring_call_result(uuid,uuid,text,integer,bytea,bigint,boolean,text,text,boolean,text,text,integer,integer)",
		"fn_be2_reclaim_structuring_attempt(uuid)");

	/**
	 * 지금 DB 연결 역할이 159 호출 기록 함수를 모두 실행할 수 있는지(BE3 2차 리뷰 P2). 이 함수들은 PUBLIC 권한이 회수돼 있어
	 * 배포 권한 스크립트가 권한 정리 함수를 부르지 않은 환경에서는 실행할 수 없다. 그 상태로 시도를 시작하면 159 기록 전에 권한 오류로
	 * 끝나면서 버전당 시도 3회만 소진되므로, 실행기는 이 값이 false면 새 시도를 시작하지 않는다.
	 */
	public boolean writable() {
		Boolean ok = jdbc.queryForObject("""
			SELECT coalesce(bool_and(to_regprocedure(f.signature) IS NOT NULL
			       AND has_function_privilege(current_user, to_regprocedure(f.signature), 'EXECUTE')), false)
			FROM unnest(CAST(:signatures AS text[])) AS f(signature)
			""", new MapSqlParameterSource("signatures", WRITE_FUNCTIONS.toArray(String[]::new)), Boolean.class);
		return Boolean.TRUE.equals(ok);
	}

	/** 호출이 길 때 임대를 늘린다(AI 11-10: 호출 중 lease 연장). 임대를 잃었으면 false. */
	public boolean extendLease(UUID runId, UUID token, Duration ttl, Instant now) {
		return jdbc.update("""
			UPDATE processing_run SET lease_expires_at = :until
			WHERE id = :run AND lease_token = :token AND run_status = 'PROCESSING' AND lease_expires_at > :now
			""", new MapSqlParameterSource("until", Timestamp.from(now.plus(ttl))).addValue("run", runId)
			.addValue("token", token).addValue("now", Timestamp.from(now))) == 1;
	}

	/**
	 * 같은 공고 버전의 <b>다른 시도</b>(AI 후처리가 응답하지 못해 닫힌 시도)에서 같은 모델 요청(단계·AI 요청 SHA·송신 바이트 SHA가 모두 같음)에 대해
	 * 끝까지 받은 성공 응답 본문.
	 * 후처리 장애로 닫힌 시도의 유료 응답을 다음 시도가 다시 사서 받지 않게 한다(AI 11-12, AI 후처리 500 복구).
	 * 모델 요청 바이트에는 시도·요청 id가 들어가지 않아 입력·추출 버전이 같으면 SHA가 같다. 본문이 정리(30일)됐거나
	 * 불완전·실패·모름이면 없음. 가장 최근 응답을 쓴다.
	 * <p><b>stage2에서 끝난 시도의 stage1(11-12, AI)</b>: 원 시도가 후처리 장애가 아니어도, 그 시도 안에서 이 stage1 응답 뒤에
	 * stage2 모델 호출이 실제로 나갔다면(= AI 후처리가 stage1 응답을 받아들여 다음 단계를 낸 것) stage1 응답만 다시 쓴다. stage2 출력
	 * 한도 초과처럼 stage2에서 끝난 시도를 stage2 한 번으로 복구하기 위한 것이다. 실패 사유로 넓히지 않고 호출 기록으로 판단하며,
	 * stage2 응답은 이 경로로 재사용하지 않는다. 요청 SHA·응답 완결·본문 SHA 검사는 같다.</p>
	 */
	public Optional<Reused> reusableModelResponse(UUID revisionId, UUID runId, StructuringModelRequest request) {
		Objects.requireNonNull(request, "request");
		return jdbc.query("""
			SELECT c.id, c.processing_run_id, c.response_body, c.response_sha256 FROM notice_structuring_call c
			JOIN processing_run pr ON pr.id = c.processing_run_id
			WHERE c.opportunity_revision_id = :rev AND c.processing_run_id <> :run AND c.call_kind = 'MODEL'
			  -- 원 시도가 AI 후처리가 응답하지 못해 닫힌 경우만(모델 출력 때문에 거절·실패한 시도의 응답은 다시 쓰지 않는다,
			  -- BE3 P2). 거절·4xx·저장 거절이면 같은 응답이 같은 실패를 낸다
			  AND pr.run_status = 'FAILED'
			  AND (pr.error_code LIKE :unavailable
			       OR (:stage = 'stage1' AND EXISTS (
			             SELECT 1 FROM notice_structuring_call s2
			             WHERE s2.processing_run_id = c.processing_run_id AND s2.call_kind = 'MODEL'
			               AND s2.stage_name = 'stage2' AND s2.call_seq > c.call_seq)))
			  AND c.stage_name = :stage AND c.ai_request_sha256 = :aiSha AND c.ai_wire_request_sha256 = :wireSha
			  AND c.request_sha256 = :wireSha AND c.call_status = 'RESPONDED' AND c.response_complete IS TRUE
			  AND c.error_code IS NULL AND c.http_status BETWEEN 200 AND 299
			  AND c.response_body IS NOT NULL AND c.body_purged_at IS NULL
			  AND octet_length(c.response_body) = c.response_bytes_observed
			  AND c.response_sha256 IS NOT NULL
			ORDER BY c.responded_at DESC, c.id
			""", new MapSqlParameterSource("rev", revisionId).addValue("run", runId).addValue("stage", request.stage())
			.addValue("aiSha", request.requestSha256()).addValue("wireSha", request.wireRequestSha256())
			.addValue("unavailable", PostprocessModelStage.AI_UNAVAILABLE + "%"),
			(rs, n) -> {
				byte[] body = rs.getBytes("response_body");
				// 보관 본문이 기록한 응답 SHA와 같을 때만(본문 손상·잘림 배제)
				return StructuringModelRequest.sha256(body).equals(rs.getString("response_sha256"))
					? new Reused(rs.getObject("id", UUID.class), rs.getObject("processing_run_id", UUID.class), body) : null;
			}).stream().filter(Objects::nonNull).findFirst();
	}

	/**
	 * 재사용할 보관 응답.
	 *
	 * @param callId 원 MODEL 159 행 id
	 * @param runId  원 시도 id
	 */
	public record Reused(UUID callId, UUID runId, byte[] body) {
	}

	/** MODEL 호출 확정(PREPARED). 보낼 바이트와 SHA는 {@link StructuringModelRequest#prepare}가 검증한 그대로. */
	public UUID prepareModel(UUID runId, UUID lease, StructuringModelRequest request) {
		Objects.requireNonNull(request, "request");
		return jdbc.queryForObject("""
			SELECT fn_be2_prepare_structuring_call(:run, :lease, 'MODEL', :stage, :aiSha, :wireSha, :body, NULL,
			                                       :requestMax, :responseMax)
			""", new MapSqlParameterSource("run", runId).addValue("lease", lease).addValue("stage", request.stage())
			.addValue("aiSha", request.requestSha256()).addValue("wireSha", request.wireRequestSha256())
			.addValue("body", request.bytes()).addValue("requestMax", StructuringModelRequest.MAX_REQUEST_BYTES)
			.addValue("responseMax", RESPONSE_MAX_BYTES), UUID.class);
	}

	/** AI 후처리 호출 확정(PREPARED). 본문은 보관하지 않고 실제로 보낼 바이트의 SHA만 남긴다. */
	public UUID prepareAiPostprocess(UUID runId, UUID lease, byte[] requestBytes) {
		if (requestBytes.length > AI_POSTPROCESS_REQUEST_MAX_BYTES) {
			throw new IllegalArgumentException("AI 후처리 요청이 상한을 넘습니다");
		}
		return jdbc.queryForObject("""
			SELECT fn_be2_prepare_structuring_call(:run, :lease, 'AI_POSTPROCESS', NULL, NULL, NULL, NULL, :sha,
			                                       :requestMax, :responseMax)
			""", new MapSqlParameterSource("run", runId).addValue("lease", lease)
			.addValue("sha", StructuringModelRequest.sha256(requestBytes))
			.addValue("requestMax", AI_POSTPROCESS_REQUEST_MAX_BYTES).addValue("responseMax", RESPONSE_MAX_BYTES), UUID.class);
	}

	/**
	 * PREPARED → SENDING. 이 호출이 커밋된 뒤에만 HTTP를 보낸다. 바깥 트랜잭션 안에서 부르면 SENDING이 커밋되기 전에 HTTP가 나갈 수
	 * 있으므로 DB에 쓰기 전에 거절한다(BE3 리뷰 P1).
	 */
	public void markSending(UUID callId, UUID lease) {
		requireNoActiveTransaction();
		jdbc.queryForObject("SELECT fn_be2_mark_structuring_call_sending(:call, :lease)::text",
			new MapSqlParameterSource("call", callId).addValue("lease", lease), String.class);
	}

	/** PREPARED → NOT_SENT(보내지 않았음이 확실할 때만). */
	public void closeNotSent(UUID callId, UUID lease, String errorCode) {
		jdbc.queryForObject("SELECT fn_be2_close_structuring_call_not_sent(:call, :lease, :code)::text",
			new MapSqlParameterSource("call", callId).addValue("lease", lease).addValue("code", errorCode), String.class);
	}

	/**
	 * 호출 결과.
	 *
	 * @param status        RESPONDED·FAILED·UNKNOWN(FAILED는 연결 전 실패·명확한 4xx만, 5xx·읽기 시간 초과·끊김은 UNKNOWN)
	 * @param responseBody  받은 바이트(상한까지)
	 * @param observedBytes 실제로 받은 바이트 수
	 * @param complete      끝까지 받았는지(상한 초과·끊김이면 false, 그러면 RESPONDED가 될 수 없음)
	 */
	public record Result(String status, Integer httpStatus, byte[] responseBody, Long observedBytes, Boolean complete,
						 String responsePhase, String errorCode, Boolean retryable, String providerRequestId,
						 String modelName, Integer inputTokens, Integer outputTokens) {
	}

	/** SENDING → RESPONDED·FAILED·UNKNOWN. 결과도 바로 커밋돼야 하므로 바깥 트랜잭션 안에서는 거절한다. */
	public void recordResult(UUID callId, UUID lease, Result r) {
		requireNoActiveTransaction();
		jdbc.queryForObject("""
			SELECT fn_be2_record_structuring_call_result(:call, :lease, :status, :http, :body, :observed, :complete, :phase,
			                                             :code, :retryable, :requestId, :model, :inTokens, :outTokens)::text
			""", new MapSqlParameterSource("call", callId).addValue("lease", lease).addValue("status", r.status())
			.addValue("http", r.httpStatus()).addValue("body", r.responseBody()).addValue("observed", r.observedBytes())
			.addValue("complete", r.complete()).addValue("phase", r.responsePhase()).addValue("code", r.errorCode())
			.addValue("retryable", r.retryable()).addValue("requestId", r.providerRequestId())
			.addValue("model", r.modelName()).addValue("inTokens", r.inputTokens()).addValue("outTokens", r.outputTokens()),
			String.class);
	}

	/** 임대가 만료된 시도 회수(SENDING → UNKNOWN, PREPARED → NOT_SENT, 시도 FAILED). 회수했으면 true. */
	public boolean reclaim(UUID runId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT fn_be2_reclaim_structuring_attempt(:run)",
			new MapSqlParameterSource("run", runId), Boolean.class));
	}

	/**
	 * 유료 호출 뒤 재시도 운영자 승인. DB 함수가 활성 운영자(users.service_role OPERATOR, ACTIVE)인지와 유료 호출이 나간 버전인지
	 * 확인하고 승인 한 건을 남긴다. 다음 새 시도 하나가 이 승인을 쓴다(BE3 리뷰 P1).
	 *
	 * <p><b>운영 앱 역할(sai42_app)로는 실행할 수 없다</b>(BE3 리뷰 P1, {@code V202611111600_02}): DB 함수는 호출자가 그
	 * 운영자인지 확인하지 못하므로 앱 역할에 실행 권한을 주지 않는다. 지금은 소유자(DB 관리) 계정에서 함수를 직접 부른다. 인증된
	 * 운영자 승인 경로가 정해지면 그 경로의 역할에만 권한을 준다. 이 메서드는 그 전까지 시험·소유자 연결에서만 동작한다.</p>
	 *
	 * @return 승인 ID
	 */
	public UUID approveRetry(UUID revisionId, UUID operatorUserId, String reason) {
		return jdbc.queryForObject("SELECT fn_be2_approve_structuring_retry(:revision, :operator, :reason)",
			new MapSqlParameterSource("revision", revisionId).addValue("operator", operatorUserId).addValue("reason", reason),
			UUID.class);
	}

	/** 본문 정리(보관 30일). 정리한 호출 수. */
	public int purgeBodies(Instant before) {
		Integer n = jdbc.queryForObject("SELECT fn_be2_purge_structuring_call_bodies(:before)",
			new MapSqlParameterSource("before", Timestamp.from(before)), Integer.class);
		return n == null ? 0 : n;
	}
}
