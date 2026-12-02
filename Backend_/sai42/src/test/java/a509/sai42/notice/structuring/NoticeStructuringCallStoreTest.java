package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.structuring.NoticeStructuringCallStore.Result;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 호출 기록(ERD 159)과 시도 시작 보호를 실제 DB로 확인한다(BE3 11-10 회신 조건).
 */
@IntegrationTest
class NoticeStructuringCallStoreTest {

	private static final Instant T = Instant.parse("2026-11-10T03:00:00Z");

	@Autowired
	NoticeStructuringCallStore calls;

	@Autowired
	NoticeResultSetStore attempts;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	PlatformTransactionManager transactionManager;

	@Test
	void MODEL은_wire_SHA와_같은_바이트만_준비하고_PREPARED_SENDING_RESPONDED_순서로만_간다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		assertThat(lease).isNotNull();
		StructuringModelRequest stage1 = StructuringModelRequest.prepare(next("normal/01.response.json"));
		StructuringModelRequest stage2 = StructuringModelRequest.prepare(next("normal/02.response.json"));

		// AI 후처리(준비) 호출: 본문 없이 보낸 바이트 SHA만
		UUID prepareCall = calls.prepareAiPostprocess(run, lease, "{\"requestId\":\"pp-1\"}".getBytes(StandardCharsets.UTF_8));
		calls.markSending(prepareCall, lease);
		calls.recordResult(prepareCall, lease, new Result("RESPONDED", 200, "{}".getBytes(StandardCharsets.UTF_8), 2L, true,
			"PREPARING", null, null, null, null, null, null));

		UUID model1 = calls.prepareModel(run, lease, stage1);
		Map<String, Object> row = jdbc.queryForMap("""
			SELECT call_seq, call_status, request_sha256, ai_wire_request_sha256, ai_request_sha256,
			       octet_length(request_body) AS len
			FROM notice_structuring_call WHERE id = ?""", model1);
		assertThat(row).containsEntry("call_seq", 2).containsEntry("call_status", "PREPARED")
			.containsEntry("request_sha256", stage1.sendSha256())
			.containsEntry("ai_wire_request_sha256", stage1.wireRequestSha256())
			.containsEntry("ai_request_sha256", stage1.requestSha256()).containsEntry("len", stage1.bytes().length);
		// 앞 단계가 응답을 받기 전에는 다음 단계를 준비할 수 없다
		assertThatThrownBy(() -> calls.prepareModel(run, lease, stage2)).isInstanceOf(DataAccessException.class);
		// SENDING 전에는 결과를 기록할 수 없다
		assertThatThrownBy(() -> calls.recordResult(model1, lease, responded())).isInstanceOf(DataAccessException.class);
		calls.markSending(model1, lease);
		calls.recordResult(model1, lease, responded());
		assertThat(jdbc.queryForObject("SELECT response_sha256 FROM notice_structuring_call WHERE id = ?", String.class, model1))
			.isEqualTo(StructuringModelRequest.sha256("{\"ok\":true}".getBytes(StandardCharsets.UTF_8)));
		// 같은 단계는 한 시도에 한 번
		assertThatThrownBy(() -> calls.prepareModel(run, lease, stage1)).isInstanceOf(DataAccessException.class);
		UUID model2 = calls.prepareModel(run, lease, stage2);
		assertThat(model2).isNotNull();

		// 잘린 응답은 RESPONDED가 될 수 없다 → UNKNOWN으로 남기고 다시 보내지 않는다
		calls.markSending(model2, lease);
		assertThatThrownBy(() -> calls.recordResult(model2, lease, new Result("RESPONDED", 200, new byte[] {1}, 99L, false,
			null, null, null, null, null, null, null))).isInstanceOf(DataAccessException.class);
		calls.recordResult(model2, lease, new Result("UNKNOWN", 200, new byte[] {1}, 99L, false, null, "RESPONSE_TRUNCATED",
			null, null, null, null, null));

		// 임대가 다르면 쓰기 거절(늦게 온 작업자)
		assertThatThrownBy(() -> calls.prepareAiPostprocess(run, UUID.randomUUID(), new byte[] {1}))
			.isInstanceOf(DataAccessException.class);
		// 표 행은 지울 수 없다
		assertThatThrownBy(() -> jdbc.update("DELETE FROM notice_structuring_call WHERE id = ?", model1))
			.isInstanceOf(DataAccessException.class);
	}

	@Test
	void wire_SHA와_다른_바이트는_DB도_거절한다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		StructuringModelRequest good = StructuringModelRequest.prepare(next("normal/01.response.json"));
		// 앱 쪽 검증(StructuringModelRequest.prepare)을 건너뛰고 DB 함수를 바로 불러도 다른 바이트는 거절된다
		assertThatThrownBy(() -> jdbc.queryForObject("""
			SELECT fn_be2_prepare_structuring_call(?, ?, 'MODEL', ?, ?, ?, ?, NULL, 1048576, 16777216)""", UUID.class,
			run, lease, good.stage(), good.requestSha256(), good.wireRequestSha256(),
			"{}".getBytes(StandardCharsets.UTF_8))).isInstanceOf(DataAccessException.class);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_structuring_call WHERE processing_run_id = ?",
			Integer.class, run)).isZero();
	}

	@Test
	void 유료_호출이_나간_버전은_승인_없이_새_시도를_못_만들고_시도는_버전당_3회까지다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		UUID model = calls.prepareModel(run, lease, StructuringModelRequest.prepare(next("normal/01.response.json")));
		calls.markSending(model, lease);
		// 응답 전에 임대가 끝남 → 회수: SENDING은 UNKNOWN, 시도는 FAILED
		jdbc.update("UPDATE processing_run SET lease_expires_at = ? WHERE id = ?", Timestamp.from(T), run);
		assertThat(calls.reclaim(run)).isTrue();
		assertThat(jdbc.queryForObject("SELECT call_status FROM notice_structuring_call WHERE id = ?", String.class, model))
			.isEqualTo("UNKNOWN");
		assertThat(jdbc.queryForObject("SELECT run_status FROM processing_run WHERE id = ?", String.class, run))
			.isEqualTo("FAILED");

		// UNKNOWN이 있는 버전: 자동 새 시도 거절
		assertThatThrownBy(() -> attempts.startAttempt(revision, "structuring/v2", List.of(), T))
			.isInstanceOf(DataAccessException.class);
		// 새 시도 행에 승인처럼 보이는 칸 값(USER·STRUCTURING_RETRY_APPROVED·actor_ref)만 넣어서는 통과하지 못한다(리뷰 P1)
		assertThatThrownBy(() -> markerOnlyAttempt(revision, 2)).isInstanceOf(DataAccessException.class);
		// 앱 역할은 승인 표에 직접 쓸 수 없다(권한 회수 + 소유자 아닌 쓰기를 막는 트리거)
		UUID someOperator = user("OPERATOR", "ACTIVE");
		// (a) 권한 정리 함수를 적용한 앱 역할: 표 쓰기 권한이 없다
		assertThatThrownBy(() -> asAppRole(false, () -> directApproval(revision, someOperator)))
			.rootCause().hasMessageContaining("permission denied for table notice_structuring_retry_approval");
		// (b) 배포 공통 GRANT가 쓰기 권한을 다시 열어도 보호 트리거가 막는다
		assertThatThrownBy(() -> asAppRole(true, () -> directApproval(revision, someOperator)))
			.rootCause().hasMessageContaining("fn_be2_approve_structuring_retry로만");
		// (c) 앱 역할은 승인 함수도 실행할 수 없다(BE3 리뷰 P1: 운영자 id만 알면 승인 행을 만들 수 있으면 안 된다)
		assertThatThrownBy(() -> asAppRole(false, () -> jdbc.queryForObject(
			"SELECT fn_be2_approve_structuring_retry(?, ?, '앱 역할 승인')", UUID.class, revision, someOperator)))
			.rootCause().hasMessageContaining("permission denied for function fn_be2_approve_structuring_retry");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_structuring_retry_approval WHERE opportunity_revision_id = ?",
			Integer.class, revision)).isZero();
		// 아래는 소유자 계정(시험 연결)으로 부른다. 운영자가 아니거나 활성 계정이 아니면 승인 함수가 거절한다
		assertThatThrownBy(() -> calls.approveRetry(revision, user("USER", "ACTIVE"), "재시도"))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> calls.approveRetry(revision, user("OPERATOR", "SUSPENDED"), "재시도"))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> calls.approveRetry(revision, UUID.randomUUID(), "재시도"))
			.isInstanceOf(DataAccessException.class);

		// 활성 운영자 승인 한 건 = 새 시도 하나
		UUID operator = user("OPERATOR", "ACTIVE");
		UUID approval = calls.approveRetry(revision, operator, "모델 응답 유실 확인 후 재시도");
		var second = attempts.startAttempt(revision, "structuring/v2", List.of(), T);
		assertThat(second.attemptNo()).isEqualTo(2);
		assertThat(jdbc.queryForObject("SELECT consumed_by_run FROM notice_structuring_retry_approval WHERE id = ?",
			UUID.class, approval)).isEqualTo(second.runId());
		attempts.finishAttempt(second.runId(), "FAILED", T, "TEST", null);
		// 쓴 승인은 다시 쓰이지 않는다
		assertThatThrownBy(() -> attempts.startAttempt(revision, "structuring/v2", List.of(), T))
			.isInstanceOf(DataAccessException.class);
		// 쓴 승인은 바꿀 수 없다(직접 쓰기 금지)
		assertThatThrownBy(() -> jdbc.update(
			"UPDATE notice_structuring_retry_approval SET consumed_by_run = NULL, consumed_at = NULL WHERE id = ?", approval))
			.isInstanceOf(DataAccessException.class);

		calls.approveRetry(revision, operator, "두 번째 재시도");
		// 쓰지 않은 승인은 버전마다 하나
		assertThatThrownBy(() -> calls.approveRetry(revision, operator, "겹친 승인")).isInstanceOf(DataAccessException.class);
		var third = attempts.startAttempt(revision, "structuring/v2", List.of(), T);
		attempts.finishAttempt(third.runId(), "FAILED", T, "TEST", null);
		// 승인이 있어도 버전당 3회까지
		calls.approveRetry(revision, operator, "세 번째 재시도");
		assertThatThrownBy(() -> attempts.startAttempt(revision, "structuring/v2", List.of(), T))
			.isInstanceOf(DataAccessException.class);
	}

	@Test
	void 공고와_무관한_일시_장애로_끝난_시도는_3회_한도에_세지_않고_4xx는_센다() throws Exception {
		// BE3 11-11: 유료 MODEL 호출 없이 AI_POSTPROCESS_UNAVAILABLE·ATTEMPT_ORPHANED·UNEXPECTED_ERROR로 끝난 시도는 빼고 센다
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		for (String code : List.of("AI_POSTPROCESS_UNAVAILABLE:TRANSPORT_ERROR", "ATTEMPT_ORPHANED", "UNEXPECTED_ERROR",
			"AI_POSTPROCESS_UNAVAILABLE:UNRECOGNIZED_ERROR")) {
			var a = attempts.startAttempt(revision, "structuring/v2", List.of(), T);
			attempts.finishAttempt(a.runId(), "FAILED", T, code, null);
		}
		assertThat(countedAttempts(revision)).isZero();
		// 같은 입력이면 다시 나는 실패(4xx·거절)는 센다: 3번이면 더 시작할 수 없다
		for (int i = 0; i < 3; i++) {
			var a = attempts.startAttempt(revision, "structuring/v2", List.of(), T);
			attempts.finishAttempt(a.runId(), "FAILED", T, "AI_POSTPROCESS_ERROR:REQUEST_INVALID", null);
		}
		assertThatThrownBy(() -> attempts.startAttempt(revision, "structuring/v2", List.of(), T))
			.isInstanceOf(DataAccessException.class).hasMessageContaining("3회까지");
		assertThat(countedAttempts(revision)).isEqualTo(3);

		// 일시 장애 사유라도 유료 MODEL 호출이 있었던 시도는 센다
		UUID paidRevision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(paidRevision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		UUID model = calls.prepareModel(run, lease, StructuringModelRequest.prepare(next("normal/01.response.json")));
		calls.markSending(model, lease);
		calls.recordResult(model, lease, new NoticeStructuringCallStore.Result("FAILED", null, null, null, null, null,
			"CONNECTION_FAILED", null, null, null, null, null));
		attempts.finishAttempt(run, "FAILED", T, "UNEXPECTED_ERROR", null);
		assertThat(jdbc.queryForObject("SELECT fn_be2_structuring_attempt_counted(id, run_status, error_code) FROM processing_run WHERE id = ?",
			Boolean.class, run)).isTrue();
	}

	@Test
	void 보내지_않은_게_확실한_GMS_실패는_승인_없이_다시_시도하고_응답_유실은_승인을_요구한다() throws Exception {
		for (var failed : List.of(new Object[] {null, "CONNECTION_FAILED"}, new Object[] {429, "HTTP_429"})) {
			UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
			UUID run = processingAttempt(revision);
			UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
			UUID model = calls.prepareModel(run, lease, StructuringModelRequest.prepare(next("normal/01.response.json")));
			calls.markSending(model, lease);
			calls.recordResult(model, lease, new NoticeStructuringCallStore.Result("FAILED", (Integer) failed[0], null, null, null,
				null, (String) failed[1], null, null, null, null, null));
			attempts.finishAttempt(run, "FAILED", T, "MODEL_FAILED:" + failed[1], null);
			// 159에는 FAILED와 사유가 그대로 남는다
			assertThat(jdbc.queryForMap("SELECT call_status, error_code FROM notice_structuring_call WHERE id = ?", model))
				.containsEntry("call_status", "FAILED").containsEntry("error_code", failed[1]);
			// 승인 없이 대상이 되고 새 시도를 만들 수 있다. 유료 호출이 아니므로 승인 함수는 거절한다
			assertThat(jdbc.queryForObject("""
				SELECT EXISTS (SELECT 1 FROM notice_structuring_call c WHERE c.opportunity_revision_id = ? AND c.call_kind = 'MODEL'
				               AND fn_be2_structuring_call_paid(c.call_status, c.error_code))""", Boolean.class, revision)).isFalse();
			assertThatThrownBy(() -> calls.approveRetry(revision, user("OPERATOR", "ACTIVE"), "재시도"))
				.isInstanceOf(DataAccessException.class);
			var again = attempts.startAttempt(revision, "structuring/v2", List.of(), T);
			// 429도 시도 횟수에는 센다(연결 실패도 MODEL_FAILED 사유라 센다)
			assertThat(again.attemptNo()).isEqualTo(2);
			attempts.finishAttempt(again.runId(), "FAILED", T, "TEST", null);
		}
		// 응답 시간 초과(UNKNOWN)는 보냈을 수 있어 승인을 요구한다
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		UUID model = calls.prepareModel(run, lease, StructuringModelRequest.prepare(next("normal/01.response.json")));
		calls.markSending(model, lease);
		calls.recordResult(model, lease, new NoticeStructuringCallStore.Result("UNKNOWN", null, null, null, null, null, "TIMEOUT",
			null, null, null, null, null));
		attempts.finishAttempt(run, "FAILED", T, "MODEL_UNKNOWN:TIMEOUT", null);
		assertThatThrownBy(() -> attempts.startAttempt(revision, "structuring/v2", List.of(), T))
			.isInstanceOf(DataAccessException.class).hasMessageContaining("운영자 승인");
	}

	/** 대상 조회·보류 조회·DB 시도 보호가 쓰는 판정 함수로 센 시도 수. */
	private int countedAttempts(UUID revision) {
		return jdbc.queryForObject("""
			SELECT count(*) FROM processing_run a WHERE a.opportunity_revision_id = ? AND a.event_type = 'PROCESSING'
			  AND a.run_type = 'NOTICE_STRUCTURING' AND a.document_id IS NULL
			  AND fn_be2_structuring_attempt_counted(a.id, a.run_status, a.error_code)""", Integer.class, revision);
	}

	@Test
	void 유료_호출이_없던_버전은_운영자가_승인할_수_없다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		assertThatThrownBy(() -> calls.approveRetry(revision, user("OPERATOR", "ACTIVE"), "재시도"))
			.isInstanceOf(DataAccessException.class);
	}

	@Test
	void 바깥_트랜잭션_안에서는_SENDING으로_바꾸지_않고_PREPARED로_남는다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		UUID model = calls.prepareModel(run, lease, StructuringModelRequest.prepare(next("normal/01.response.json")));

		assertThatThrownBy(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> calls.markSending(model, lease)))
			.isInstanceOf(IllegalStateException.class);
		assertThat(jdbc.queryForObject("SELECT call_status FROM notice_structuring_call WHERE id = ?", String.class, model))
			.isEqualTo("PREPARED");

		// 바깥 트랜잭션 없이 부르면 SENDING으로 바뀐다. 결과 기록도 바깥 트랜잭션 안에서는 거절한다
		calls.markSending(model, lease);
		assertThatThrownBy(() -> new TransactionTemplate(transactionManager)
			.executeWithoutResult(s -> calls.recordResult(model, lease, responded())))
			.isInstanceOf(IllegalStateException.class);
		assertThat(jdbc.queryForObject("SELECT call_status FROM notice_structuring_call WHERE id = ?", String.class, model))
			.isEqualTo("SENDING");
	}

	@Test
	void RESPONDED는_받은_바이트_수와_보관_본문_길이가_같아야_하고_보관_본문은_받은_바이트보다_길_수_없다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		UUID call = calls.prepareAiPostprocess(run, lease, "{\"requestId\":\"pp-1\"}".getBytes(StandardCharsets.UTF_8));
		calls.markSending(call, lease);
		byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);

		// 다 받았다면서 받은 바이트 수가 보관 길이와 다름(리뷰 P2)
		assertThatThrownBy(() -> calls.recordResult(call, lease, new Result("RESPONDED", 200, body, (long) body.length + 1,
			true, "PREPARING", null, null, null, null, null, null))).isInstanceOf(DataAccessException.class);
		// 받은 바이트 수보다 긴 본문은 어떤 상태로도 남길 수 없다
		assertThatThrownBy(() -> calls.recordResult(call, lease, new Result("UNKNOWN", 200, body, (long) body.length - 1,
			false, null, "RESPONSE_TRUNCATED", null, null, null, null, null))).isInstanceOf(DataAccessException.class);
		// AI 재현: 본문 1바이트 + 관측 16 MiB+1 + complete true → RESPONDED도, FAILED도 남길 수 없다
		long overCap = NoticeStructuringCallStore.RESPONSE_MAX_BYTES + 1L;
		for (String status : List.of("RESPONDED", "FAILED")) {
			assertThatThrownBy(() -> calls.recordResult(call, lease, new Result(status, 200, new byte[] {1}, overCap, true,
				null, null, null, null, null, null, null))).isInstanceOf(DataAccessException.class);
		}
		// 다 받았다면서 본문이 없음
		assertThatThrownBy(() -> calls.recordResult(call, lease, new Result("FAILED", 400, null, 10L, true, null,
			"BAD_REQUEST", false, null, null, null, null))).isInstanceOf(DataAccessException.class);
		assertThat(jdbc.queryForObject("SELECT call_status FROM notice_structuring_call WHERE id = ?", String.class, call))
			.isEqualTo("SENDING");

		calls.recordResult(call, lease, new Result("RESPONDED", 200, body, (long) body.length, true, "PREPARING", null, null,
			null, null, null, null));
		assertThat(jdbc.queryForObject("SELECT call_status FROM notice_structuring_call WHERE id = ?", String.class, call))
			.isEqualTo("RESPONDED");
	}

	@Test
	void 유료_호출이_없던_버전은_자동으로_새_시도를_만들_수_있다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		var first = attempts.startAttempt(revision, "structuring/v2", List.of(), T);
		assertThat(attempts.finishAttempt(first.runId(), "FAILED", T, "AI_POSTPROCESS_REJECTED", null)).isTrue();
		assertThat(attempts.startAttempt(revision, "structuring/v2", List.of(), T).attemptNo()).isEqualTo(2);
	}

	@Test
	void 기본_권한으로_앱_역할에_직접_들어간_잠금_도우미_실행_권한도_권한_정리_함수가_회수한다() {
		// BE3 제보(11-12): ALTER DEFAULT PRIVILEGES ... TO sai42_app이 있으면 함수 생성 때 앱 역할에 직접 EXECUTE가 들어가
		// PUBLIC 회수로는 사라지지 않는다. 그 상태를 직접 GRANT로 재현하고 정리 함수가 회수하는지 본다(트랜잭션 롤백)
		new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
			jdbc.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app') THEN "
				+ "CREATE ROLE sai42_app NOLOGIN; END IF; END $$");
			jdbc.execute("GRANT EXECUTE ON FUNCTION fn_be2_lock_structuring_run(uuid, uuid) TO sai42_app");
			jdbc.execute("GRANT EXECUTE ON FUNCTION fn_be2_approve_structuring_retry(uuid, uuid, text) TO sai42_app");
			assertThat(executable("fn_be2_lock_structuring_run(uuid,uuid)")).isTrue();

			jdbc.queryForList("SELECT fn_be2_restrict_structuring_call_privileges('sai42_app')");

			assertThat(executable("fn_be2_lock_structuring_run(uuid,uuid)")).isFalse();
			assertThat(executable("fn_be2_approve_structuring_retry(uuid,uuid,text)")).isFalse();
			assertThat(executable("fn_be2_prepare_structuring_call(uuid,uuid,text,text,text,text,bytea,text,integer,integer)"))
				.isTrue();
			s.setRollbackOnly();
		});
	}

	private boolean executable(String signature) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT has_function_privilege('sai42_app', ?, 'EXECUTE')",
			Boolean.class, signature));
	}

	// ---- 도우미 ----

	private static Result responded() {
		return new Result("RESPONDED", 200, "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), 11L, true, null, null, null,
			"req-1", "gpt-6.1-sol", 100, 20);
	}

	private UUID processingAttempt(UUID revision) {
		var attempt = attempts.startAttempt(revision, "structuring/v2", List.of(), T);
		assertThat(attempts.markProcessing(attempt.runId(), null, T)).isTrue();
		return attempt.runId();
	}

	/** 이 트랜잭션 안에서만 앱 역할을 준비해(없으면 만들고 권한 정리 함수 적용) 그 역할로 실행한다. 끝나면 롤백된다. */
	private void asAppRole(boolean reopenWrites, Runnable body) {
		new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
			jdbc.execute("DO $$ BEGIN IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'sai42_app') THEN "
				+ "CREATE ROLE sai42_app NOLOGIN; END IF; END $$");
			jdbc.queryForList("SELECT fn_be2_restrict_structuring_call_privileges('sai42_app')");
			jdbc.execute("GRANT USAGE ON SCHEMA " + jdbc.queryForObject("SELECT current_schema()", String.class)
				+ " TO sai42_app");
			if (reopenWrites) {
				jdbc.execute("GRANT INSERT, UPDATE ON notice_structuring_retry_approval TO sai42_app");
				jdbc.execute("GRANT EXECUTE ON FUNCTION fn_be2_is_table_owner(regclass) TO sai42_app");
			}
			jdbc.execute("SET LOCAL ROLE sai42_app");
			body.run();
		});
	}

	private void directApproval(UUID revision, UUID operator) {
		jdbc.update("""
			INSERT INTO notice_structuring_retry_approval (id, opportunity_revision_id, approved_by, reason, approved_at)
			VALUES (?, ?, ?, '직접 승인', now())""", IdGenerator.newId(), revision, operator);
	}

	private UUID user(String role, String status) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,
			                  email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password',?,?,now())""", id, id + "@example.test", role, status);
		return id;
	}

	private UUID markerOnlyAttempt(UUID revision, int attemptNo) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO processing_run (id, opportunity_revision_id, event_type, run_type, run_status, policy_version,
			                            attempt_no, input_refs_json, actor_type, actor_ref, reason_code)
			VALUES (?, ?, 'PROCESSING', 'NOTICE_STRUCTURING', 'QUEUED', 'structuring/v2', ?, '[]'::jsonb, 'USER',
			        'operator-1', 'STRUCTURING_RETRY_APPROVED')""", id, revision, attemptNo);
		return id;
	}

	private static JsonNode next(String name) throws Exception {
		try (InputStream in = Objects.requireNonNull(NoticeStructuringCallStoreTest.class
			.getResourceAsStream("/contracts/ai-structuring-v2/" + name))) {
			return JsonMapper.builder().build().readTree(in).get("nextModelRequest");
		}
	}

	private UUID opportunity(String unitType) {
		UUID id = IdGenerator.newId();
		String key = "R26SC" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), unitType, key,
			"APPLICATION_UNIT".equals(unitType) ? "DEFAULT" : "");
		return id;
	}

	private UUID revision(UUID opportunityId, String status) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '구조화 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?)
			""", id, opportunityId, "in-" + id, "cn-" + id, status,
			"FINALIZED".equals(status) ? Timestamp.from(T) : null);
		return id;
	}

	// ---- 가운데 구간(PostprocessModelStage): 표본 normal/01→03을 가짜 AI·가짜 GMS로 돌린다 ----

	@Autowired
	PostprocessResponseValidator validator;

	private final JsonMapper mapper = JsonMapper.builder().build();

	private byte[] sample(String name) throws Exception {
		try (InputStream in = Objects.requireNonNull(getClass().getResourceAsStream("/contracts/ai-structuring-v2/" + name))) {
			return in.readAllBytes();
		}
	}

	/** 표본 요청을 BE 요청 객체로 읽어 다시 쓴 것(표본에서 생략한 reason은 null로 나간다 — 스키마 기본값 null, 허용). */
	private JsonNode asWire(String name) throws Exception {
		return mapper.readTree(mapper.writeValueAsBytes(mapper.readValue(sample(name), PostprocessRequest.class)));
	}

	/** 표본 요청의 stages.stageN.response(= 그 단계 GMS 응답 원문). */
	private byte[] gmsResponse(String request, String stage) throws Exception {
		return mapper.writeValueAsBytes(mapper.readTree(sample(request)).path("stages").path(stage).path("response"));
	}

	private PostprocessModelStage stage(List<byte[]> aiResponses, List<byte[]> sentToAi, List<String> sentToModel,
		Map<String, byte[]> modelReplies, NoticeModelSender.Reply override) throws Exception {
		PostprocessRequest first = mapper.readValue(sample("normal/01.request.json"), PostprocessRequest.class);
		java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
		PostprocessModelStage.PostprocessCaller ai = body -> {
			sentToAi.add(body);
			byte[] reply = aiResponses.get(n.getAndIncrement());
			return new a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient.Raw(200, reply, mapper.readTree(reply));
		};
		NoticeModelSender gms = request -> {
			sentToModel.add(request.stage() + ":" + StructuringModelRequest.sha256(request.bytes()));
			return override != null ? override : NoticeModelSender.Reply.responded(200, modelReplies.get(request.stage()));
		};
		return new PostprocessModelStage((attempt, extraction) -> first, validator, calls, ai, gms,
			() -> java.util.Optional.of(first.extraction()), (rev, run, request, validated) -> UUID.nameUUIDFromBytes(
				validated.resultContentSha256().getBytes(StandardCharsets.UTF_8)), mapper, java.time.Clock.systemUTC());
	}

	@Test
	void 가운데_구간은_준비_stage1_stage2_FINAL을_표본과_같은_요청으로_잇고_호출마다_159를_남긴다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		List<byte[]> toAi = new java.util.ArrayList<>();
		List<String> toModel = new java.util.ArrayList<>();
		PostprocessModelStage stage = stage(
			List.of(sample("normal/01.response.json"), sample("normal/02.response.json"), sample("normal/03.response.json")),
			toAi, toModel, Map.of("stage1", gmsResponse("normal/02.request.json", "stage1"),
				"stage2", gmsResponse("normal/03.request.json", "stage2")), null);
		assertThat(stage.available()).isTrue();

		NoticeStructuringModelStage.Outcome outcome = stage.run(
			new NoticeStructuringModelStage.Attempt(revision, run, lease, UUID.randomUUID()));

		assertThat(outcome.errorCode()).isNull();
		assertThat(outcome.isFinished()).isTrue();
		assertThat(outcome.finalResponse().path("responsePhase").asString()).isEqualTo("FINAL");
		// 두 번째·세 번째 후처리 요청 = 표본 02·03 요청(직전 단계 RESPONDED·AI requestSha256·GMS 응답만 채움)
		assertThat(toAi).hasSize(3);
		assertThat(mapper.readTree(toAi.get(1))).isEqualTo(asWire("normal/02.request.json"));
		assertThat(mapper.readTree(toAi.get(2))).isEqualTo(asWire("normal/03.request.json"));
		// 159: AI → MODEL(stage1) → AI → MODEL(stage2) → AI, 모두 RESPONDED. 보낸 바이트 SHA가 기록과 같다
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT call_kind, call_status, request_sha256 FROM notice_structuring_call WHERE processing_run_id = ? ORDER BY call_seq""",
			run);
		assertThat(rows).extracting(r -> r.get("call_kind") + ":" + r.get("call_status")).containsExactly(
			"AI_POSTPROCESS:RESPONDED", "MODEL:RESPONDED", "AI_POSTPROCESS:RESPONDED", "MODEL:RESPONDED",
			"AI_POSTPROCESS:RESPONDED");
		assertThat(rows.get(0).get("request_sha256")).isEqualTo(StructuringModelRequest.sha256(toAi.get(0)));
		assertThat(rows.get(1).get("request_sha256")).isEqualTo(toModel.get(0).substring("stage1:".length()));
		assertThat(toModel).extracting(s -> s.substring(0, 6)).containsExactly("stage1", "stage2");
	}

	@Test
	void 후처리_장애로_닫힌_시도의_stage1_응답은_승인된_다음_시도가_GMS를_다시_부르지_않고_재사용해_FINAL까지_간다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		Map<String, byte[]> replies = Map.of("stage1", gmsResponse("normal/02.request.json", "stage1"),
			"stage2", gmsResponse("normal/03.request.json", "stage2"));
		List<String> toModel = new java.util.ArrayList<>();
		PostprocessRequest first = mapper.readValue(sample("normal/01.request.json"), PostprocessRequest.class);
		NoticeModelSender gms = request -> {
			toModel.add(request.stage());
			return NoticeModelSender.Reply.responded(200, replies.get(request.stage()));
		};

		// 1번 시도: 준비 → stage1(GMS 유료) → 후처리가 계속 500 → AI_POSTPROCESS_UNAVAILABLE
		java.util.concurrent.atomic.AtomicInteger n1 = new java.util.concurrent.atomic.AtomicInteger();
		byte[] preparing = sample("normal/01.response.json");
		PostprocessModelStage.PostprocessCaller broken = body -> {
			if (n1.getAndIncrement() == 0) {
				byte[] reply = preparing;
				return new a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient.Raw(200, reply, mapper.readTree(reply));
			}
			throw new a509.sai42.integration.ai.structuring.StructuringApiException(500, "UNRECOGNIZED_ERROR", null, "500");
		};
		UUID run1 = processingAttempt(revision);
		UUID lease1 = calls.lease(run1, Duration.ofMinutes(5), Instant.now());
		NoticeStructuringModelStage.Outcome failed = modelStage(first, broken, gms).run(
			new NoticeStructuringModelStage.Attempt(revision, run1, lease1, UUID.randomUUID()));
		assertThat(failed.errorCode()).startsWith(PostprocessModelStage.AI_UNAVAILABLE);
		assertThat(toModel).containsExactly("stage1");
		attempts.finishAttempt(run1, "FAILED", T, failed.errorCode(), null);

		// 유료 호출이 나간 버전: 승인 없이 새 시도 불가 → 운영자 승인 한 건으로 2번 시도
		assertThatThrownBy(() -> attempts.startAttempt(revision, "structuring/v2", List.of(), T))
			.isInstanceOf(DataAccessException.class);
		calls.approveRetry(revision, user("OPERATOR", "ACTIVE"), "후처리 500 수정 뒤 재개");
		UUID run2 = attempts.startAttempt(revision, "structuring/v2", List.of(), T).runId();
		assertThat(attempts.markProcessing(run2, null, T)).isTrue();
		UUID lease2 = calls.lease(run2, Duration.ofMinutes(5), Instant.now());
		java.util.concurrent.atomic.AtomicInteger n2 = new java.util.concurrent.atomic.AtomicInteger();
		List<byte[]> toAi = new java.util.ArrayList<>();
		List<byte[]> fixed = List.of(sample("normal/01.response.json"), sample("normal/02.response.json"),
			sample("normal/03.response.json"));
		PostprocessModelStage.PostprocessCaller healthy = body -> {
			toAi.add(body);
			byte[] reply = fixed.get(n2.getAndIncrement());
			return new a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient.Raw(200, reply, mapper.readTree(reply));
		};

		// 복구 설정: 이 버전은 보관 응답을 만든 추출 버전으로 고정(기본 스펙이 바뀐 것을 흉내 내려고 스펙은 다른 값을 준다)
		PostprocessModelStage recovering = modelStage(first, healthy, gms, java.util.Optional.of(
			new PostprocessRequest.Extraction("v9", "other", "seg-x", "x1", "x2", 3)));
		recovering.recovery = recoveryFor(revision, first.extraction());
		NoticeStructuringModelStage.Outcome outcome = recovering.run(
			new NoticeStructuringModelStage.Attempt(revision, run2, lease2, UUID.randomUUID()));

		assertThat(outcome.errorCode()).isNull();
		assertThat(outcome.isFinished()).isTrue();
		// 첫 후처리 요청이 고정 추출 버전으로 나갔다(기본 스펙 v9가 아님)
		assertThat(mapper.readTree(toAi.get(0)).path("extraction").path("profile").asString()).isEqualTo(first.extraction().profile());
		assertThat(mapper.readTree(toAi.get(0)).path("postprocessSchemaMajor").asInt()).isEqualTo(2);
		// stage1은 재사용(GMS 호출 없음), stage2만 새로 보냄
		assertThat(toModel).containsExactly("stage1", "stage2");
		// 재사용한 응답이 표본과 같은 다음 후처리 요청을 만든다
		assertThat(mapper.readTree(toAi.get(1))).isEqualTo(asWire("normal/02.request.json"));
		// 2번 시도의 159: 보내지 않은 stage1 MODEL 행은 없고 stage2만 있다
		assertThat(jdbc.queryForList("""
			SELECT call_kind || ':' || coalesce(stage_name, '-') FROM notice_structuring_call WHERE processing_run_id = ? ORDER BY call_seq""",
			String.class, run2)).containsExactly("AI_POSTPROCESS:-", "AI_POSTPROCESS:-", "MODEL:stage2", "AI_POSTPROCESS:-");
	}

	@Test
	void 재사용은_같은_공고_버전의_같은_요청에_끝까지_받은_성공_응답만이고_다른_버전이나_본문_정리된_응답은_쓰지_않는다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		StructuringModelRequest model = StructuringModelRequest.prepare(next("normal/01.response.json"));
		UUID call = calls.prepareModel(run, lease, model);
		calls.markSending(call, lease);
		byte[] body = gmsResponse("normal/02.request.json", "stage1");
		calls.recordResult(call, lease, PostprocessModelStage.record(NoticeModelSender.Reply.responded(200, body)));
		// 원 시도가 아직 진행 중이면 쓰지 않는다(후처리 장애로 닫힌 시도만)
		assertThat(calls.reusableModelResponse(revision, UUID.randomUUID(), model)).isEmpty();
		attempts.finishAttempt(run, "FAILED", T, PostprocessModelStage.AI_UNAVAILABLE + ":UNRECOGNIZED_ERROR", null);

		// 같은 시도에서는 쓰지 않는다(그 시도는 이미 받았다)
		assertThat(calls.reusableModelResponse(revision, run, model)).isEmpty();
		// 다른 시도(같은 버전)는 그대로 받고, 원 호출·원 시도 id를 함께 준다(감사용)
		assertThat(calls.reusableModelResponse(revision, UUID.randomUUID(), model)).hasValueSatisfying(r -> {
			assertThat(r.body()).isEqualTo(body);
			assertThat(r.callId()).isEqualTo(call);
			assertThat(r.runId()).isEqualTo(run);
		});
		// 다른 공고 버전은 쓰지 않는다
		assertThat(calls.reusableModelResponse(revision(opportunity("ANNOUNCEMENT"), "FINALIZED"), UUID.randomUUID(), model))
			.isEmpty();
		// 본문이 정리(30일)된 응답은 쓰지 않는다
		jdbc.update("UPDATE notice_structuring_call SET body_purged_at = now() WHERE id = ?", call);
		assertThat(calls.reusableModelResponse(revision, UUID.randomUUID(), model)).isEmpty();
	}

	@Test
	void 복구_대상_버전은_보관_응답을_쓸_수_없으면_stage1을_새로_보내지_않고_끝내고_대상_밖_버전은_그대로_보낸다() throws Exception {
		PostprocessRequest first = mapper.readValue(sample("normal/01.request.json"), PostprocessRequest.class);
		List<String> toModel = new java.util.ArrayList<>();
		byte[] stage1Reply = gmsResponse("normal/02.request.json", "stage1");
		byte[] preparing = sample("normal/01.response.json");
		NoticeModelSender gms = request -> {
			toModel.add(request.stage());
			return NoticeModelSender.Reply.responded(200, stage1Reply);
		};
		PostprocessModelStage.PostprocessCaller ai = body -> {
			byte[] reply = preparing;
			return new a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient.Raw(200, reply, mapper.readTree(reply));
		};
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		PostprocessModelStage stage = modelStage(first, ai, gms);
		stage.recovery = recoveryFor(revision, first.extraction());

		NoticeStructuringModelStage.Outcome outcome = stage.run(new NoticeStructuringModelStage.Attempt(revision, run, lease,
			UUID.randomUUID()));

		assertThat(outcome.errorCode()).isEqualTo(StructuringRecovery.STAGE1_NOT_REUSABLE);
		assertThat(toModel).isEmpty();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_structuring_call WHERE processing_run_id = ? AND call_kind = 'MODEL'",
			Integer.class, run)).isZero();
		// 설정 검사: 대상이 있으면 추출 버전을 모두 고정해야 한다
		assertThatThrownBy(() -> new StructuringRecovery(revision, "v4.3", null, "seg", "s1", "s2", 2))
			.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new StructuringRecovery(revision, "v4.3", "s", "seg", "s1", "s2", 9))
			.isInstanceOf(IllegalArgumentException.class);
		assertThat(StructuringRecovery.NONE.pinnedFor(revision)).isEmpty();
	}

	@Test
	void 보관_본문이_기록한_응답_SHA와_다르면_재사용하지_않는다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		StructuringModelRequest model = StructuringModelRequest.prepare(next("normal/01.response.json"));
		UUID call = calls.prepareModel(run, lease, model);
		calls.markSending(call, lease);
		calls.recordResult(call, lease, PostprocessModelStage.record(
			NoticeModelSender.Reply.responded(200, gmsResponse("normal/02.request.json", "stage1"))));
		attempts.finishAttempt(run, "FAILED", T, PostprocessModelStage.AI_UNAVAILABLE + ":UNRECOGNIZED_ERROR", null);
		assertThat(calls.reusableModelResponse(revision, UUID.randomUUID(), model)).isPresent();

		// 기록한 SHA를 다른 값으로(본문 손상을 흉내, 보호 트리거를 피해 소유자 복제 모드로)
		new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(st -> {
			jdbc.execute("SET LOCAL session_replication_role = replica");
			jdbc.update("UPDATE notice_structuring_call SET response_sha256 = ? WHERE id = ?", "0".repeat(64), call);
		});
		assertThat(calls.reusableModelResponse(revision, UUID.randomUUID(), model)).isEmpty();
	}

	@Test
	void stage2까지_나갔다가_끝난_시도는_stage1_응답만_재사용하고_stage2_응답은_재사용하지_않는다() throws Exception {
		StructuringModelRequest stage1 = StructuringModelRequest.prepare(next("normal/01.response.json"));
		StructuringModelRequest stage2 = StructuringModelRequest.prepare(next("normal/02.response.json"));
		byte[] body1 = gmsResponse("normal/02.request.json", "stage1");
		byte[] body2 = gmsResponse("normal/03.request.json", "stage2");

		// stage1 정상 → stage2 출력 한도로 잘려 필수 입력 미처리로 끝난 시도(AI 11-12 지정 공고)
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		UUID call1 = calls.prepareModel(run, lease, stage1);
		calls.markSending(call1, lease);
		calls.recordResult(call1, lease, PostprocessModelStage.record(NoticeModelSender.Reply.responded(200, body1)));
		UUID call2 = calls.prepareModel(run, lease, stage2);
		calls.markSending(call2, lease);
		calls.recordResult(call2, lease, PostprocessModelStage.record(NoticeModelSender.Reply.responded(200, body2)));
		// 시도가 아직 진행 중이면 쓰지 않는다
		assertThat(calls.reusableModelResponse(revision, UUID.randomUUID(), stage1)).isEmpty();
		attempts.finishAttempt(run, "FAILED", T, "REQUIRED_INPUT_NOT_PROCESSED", null);

		// stage1: 그 시도에서 stage2가 나갔으므로(후처리가 stage1을 받아들임) 다시 쓴다
		assertThat(calls.reusableModelResponse(revision, UUID.randomUUID(), stage1)).hasValueSatisfying(r -> {
			assertThat(r.body()).isEqualTo(body1);
			assertThat(r.callId()).isEqualTo(call1);
			assertThat(r.runId()).isEqualTo(run);
		});
		// stage2: 끝까지 받은 응답이어도 다시 쓰지 않는다(후처리 장애로 닫힌 시도가 아님)
		assertThat(calls.reusableModelResponse(revision, UUID.randomUUID(), stage2)).isEmpty();
		// 본문이 정리된 stage1은 쓰지 않는다(보관·무결성 검사는 그대로)
		jdbc.update("UPDATE notice_structuring_call SET body_purged_at = now() WHERE id = ?", call1);
		assertThat(calls.reusableModelResponse(revision, UUID.randomUUID(), stage1)).isEmpty();

		// 같은 실패 사유여도 stage2가 나가지 않은 시도의 stage1은 쓰지 않는다(사유가 아니라 호출 기록으로 판단)
		UUID other = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID otherRun = processingAttempt(other);
		UUID otherLease = calls.lease(otherRun, Duration.ofMinutes(5), Instant.now());
		UUID otherCall = calls.prepareModel(otherRun, otherLease, stage1);
		calls.markSending(otherCall, otherLease);
		calls.recordResult(otherCall, otherLease, PostprocessModelStage.record(NoticeModelSender.Reply.responded(200, body1)));
		attempts.finishAttempt(otherRun, "FAILED", T, "REQUIRED_INPUT_NOT_PROCESSED", null);
		assertThat(calls.reusableModelResponse(other, UUID.randomUUID(), stage1)).isEmpty();
	}

	@Test
	void 후처리가_거절하거나_4xx로_끝난_시도의_응답은_복구에서도_쓰지_않고_일반_경로는_재사용하지_않고_GMS를_새로_부른다() throws Exception {
		StructuringModelRequest model = StructuringModelRequest.prepare(next("normal/01.response.json"));
		byte[] body = gmsResponse("normal/02.request.json", "stage1");
		// 모델 출력 때문에 끝난 시도(거절·4xx·저장 거절): 같은 응답은 같은 실패를 낸다(BE3 P2)
		for (String code : List.of("AI_POSTPROCESS_REJECTED:OUTCOME_INVALID", "AI_POSTPROCESS_ERROR:REQUEST_INVALID",
			"RESULT_REJECTED:EVIDENCE_MISSING")) {
			UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
			UUID run = processingAttempt(revision);
			UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
			UUID call = calls.prepareModel(run, lease, model);
			calls.markSending(call, lease);
			calls.recordResult(call, lease, PostprocessModelStage.record(NoticeModelSender.Reply.responded(200, body)));
			attempts.finishAttempt(run, "FAILED", T, code, null);
			assertThat(calls.reusableModelResponse(revision, UUID.randomUUID(), model)).as(code).isEmpty();
		}

		// 일반 경로(복구 설정 없음): 후처리 장애로 닫힌 시도가 있어도 새 시도는 GMS를 다시 부른다
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		PostprocessRequest first = mapper.readValue(sample("normal/01.request.json"), PostprocessRequest.class);
		List<String> toModel = new java.util.ArrayList<>();
		NoticeModelSender gms = request -> {
			toModel.add(request.stage());
			return NoticeModelSender.Reply.responded(200, body);
		};
		byte[] preparing = sample("normal/01.response.json");
		PostprocessModelStage.PostprocessCaller downAfterFirst = new PostprocessModelStage.PostprocessCaller() {
			private int n;

			@Override
			public a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient.Raw call(byte[] b) {
				if (n++ == 0) {
					return new a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient.Raw(200, preparing,
						mapper.readTree(preparing));
				}
				throw new a509.sai42.integration.ai.structuring.StructuringApiException(500, "UNRECOGNIZED_ERROR", null, "500");
			}
		};
		UUID run1 = processingAttempt(revision);
		var first1 = modelStage(first, downAfterFirst, gms).run(new NoticeStructuringModelStage.Attempt(revision, run1,
			calls.lease(run1, Duration.ofMinutes(5), Instant.now()), UUID.randomUUID()));
		assertThat(first1.errorCode()).startsWith(PostprocessModelStage.AI_UNAVAILABLE);
		attempts.finishAttempt(run1, "FAILED", T, first1.errorCode(), null);
		calls.approveRetry(revision, user("OPERATOR", "ACTIVE"), "일반 경로 재시도");
		UUID run2 = attempts.startAttempt(revision, "structuring/v2", List.of(), T).runId();
		assertThat(attempts.markProcessing(run2, null, T)).isTrue();
		PostprocessModelStage.PostprocessCaller downAgain = new PostprocessModelStage.PostprocessCaller() {
			private int n;

			@Override
			public a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient.Raw call(byte[] b) {
				if (n++ == 0) {
					return new a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient.Raw(200, preparing,
						mapper.readTree(preparing));
				}
				throw new a509.sai42.integration.ai.structuring.StructuringApiException(500, "UNRECOGNIZED_ERROR", null, "500");
			}
		};
		modelStage(first, downAgain, gms).run(new NoticeStructuringModelStage.Attempt(revision, run2,
			calls.lease(run2, Duration.ofMinutes(5), Instant.now()), UUID.randomUUID()));
		// stage1을 두 시도 모두 GMS로 보냈다(일반 경로는 재사용하지 않음)
		assertThat(toModel).containsExactly("stage1", "stage1");
	}

	private StructuringRecovery recoveryFor(UUID revision, PostprocessRequest.Extraction e) {
		return new StructuringRecovery(revision, e.profile(), e.schemaVersion(), e.segmentationVersion(), e.stage1PromptVersion(),
			e.stage2PromptVersion(), e.schemaMajor());
	}

	private PostprocessModelStage modelStage(PostprocessRequest first, PostprocessModelStage.PostprocessCaller ai,
		NoticeModelSender gms) {
		return modelStage(first, ai, gms, java.util.Optional.of(first.extraction()));
	}

	/** 요청은 받은 추출 버전으로 표본 요청의 extraction·major만 바꿔 만든다(고정 추출 버전이 실제로 쓰였는지 보려고). */
	private PostprocessModelStage modelStage(PostprocessRequest first, PostprocessModelStage.PostprocessCaller ai,
		NoticeModelSender gms, java.util.Optional<PostprocessRequest.Extraction> spec) {
		PostprocessModelStage stage = new PostprocessModelStage((attempt, extraction) -> new PostprocessRequest(first.requestId(),
			extraction.schemaMajor(), first.noticeVersionId(), first.structuringAttemptId(), extraction, first.requestedAreas(),
			first.sourceScope(), first.sourceManifest(), first.blocks(), first.stages(), first.requestedInputs()),
			validator, calls, ai, gms, () -> spec, (rev, run, request, validated) -> UUID.nameUUIDFromBytes(
				validated.resultContentSha256().getBytes(StandardCharsets.UTF_8)), mapper, java.time.Clock.systemUTC());
		stage.retryWait = ms -> { };
		return stage;
	}

	@Test
	void 가운데_구간은_GMS가_UNKNOWN이면_다시_보내지_않고_그_사유로_끝난다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		List<String> toModel = new java.util.ArrayList<>();
		PostprocessModelStage stage = stage(List.of(sample("normal/01.response.json")), new java.util.ArrayList<>(), toModel,
			Map.of(), new NoticeModelSender.Reply("UNKNOWN", null, null, "TIMEOUT", null, null, null, null));

		NoticeStructuringModelStage.Outcome outcome = stage.run(
			new NoticeStructuringModelStage.Attempt(revision, run, lease, UUID.randomUUID()));

		assertThat(outcome.errorCode()).isEqualTo("MODEL_UNKNOWN:TIMEOUT");
		assertThat(toModel).hasSize(1);
		assertThat(jdbc.queryForList("""
			SELECT call_kind || ':' || call_status FROM notice_structuring_call WHERE processing_run_id = ? ORDER BY call_seq""",
			String.class, run)).containsExactly("AI_POSTPROCESS:RESPONDED", "MODEL:UNKNOWN");
	}

	@Test
	void 가운데_구간은_GMS_응답을_끝까지_못_받으면_받은_접두부와_수신_크기를_159에_남기고_끝난다() throws Exception {
		// AI 리뷰 P2
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		byte[] prefix = "{\"id\":\"resp_".getBytes(StandardCharsets.UTF_8);
		PostprocessModelStage stage = stage(List.of(sample("normal/01.response.json")), new java.util.ArrayList<>(),
			new java.util.ArrayList<>(), Map.of(),
			new NoticeModelSender.Reply("UNKNOWN", 200, prefix, "RESPONSE_INCOMPLETE", null, null, null, null, 4096L, false));

		NoticeStructuringModelStage.Outcome outcome = stage.run(
			new NoticeStructuringModelStage.Attempt(revision, run, lease, UUID.randomUUID()));

		assertThat(outcome.errorCode()).isEqualTo("MODEL_UNKNOWN:RESPONSE_INCOMPLETE");
		Map<String, Object> row = jdbc.queryForMap("""
			SELECT call_status, http_status, octet_length(response_body) AS len, response_bytes_observed, response_complete, error_code
			FROM notice_structuring_call WHERE processing_run_id = ? AND call_kind = 'MODEL'""", run);
		assertThat(row).containsEntry("call_status", "UNKNOWN").containsEntry("http_status", 200)
			.containsEntry("len", prefix.length).containsEntry("response_bytes_observed", 4096L)
			.containsEntry("response_complete", false).containsEntry("error_code", "RESPONSE_INCOMPLETE");
	}

	@Test
	void 가운데_구간은_159_함수_실행_권한이_없는_역할이면_쓸_수_없다() throws Exception {
		// BE3 2차 리뷰 P2: 배포 권한 스크립트가 빠진 채 켜면 시도가 159 기록 전에 권한 오류로 끝나 버전당 3회만 소진된다
		PostprocessModelStage stage = stage(List.of(), new java.util.ArrayList<>(), new java.util.ArrayList<>(), Map.of(), null);
		assertThat(calls.writable()).as("시험 연결(소유자)").isTrue();
		assertThat(stage.available()).isTrue();

		String role = "be2_no_call_grant_" + UUID.randomUUID().toString().substring(0, 8);
		new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
			jdbc.execute("CREATE ROLE " + role + " NOLOGIN");
			jdbc.execute("GRANT USAGE ON SCHEMA " + jdbc.queryForObject("SELECT current_schema()", String.class) + " TO " + role);
			jdbc.execute("SET LOCAL ROLE " + role);
			// 권한 정리 함수를 적용하지 않은 앱 역할: 159 함수는 PUBLIC 권한이 회수돼 있어 실행할 수 없다
			assertThat(calls.writable()).isFalse();
			assertThat(stage.available()).isFalse();
			s.setRollbackOnly();
		});
		// 권한 정리 함수를 적용한 앱 역할은 실행할 수 있다
		asAppRole(false, () -> assertThat(calls.writable()).isTrue());
	}

	/** 처음 {@code failures}번은 주어진 오류를 던지고 그 뒤로는 표본 응답을 차례로 주는 가짜 AI. */
	private PostprocessModelStage flakyStage(int failures, a509.sai42.integration.ai.structuring.StructuringApiException error,
		List<byte[]> aiResponses, List<byte[]> sentToAi, Map<String, byte[]> modelReplies, List<Long> waits) throws Exception {
		PostprocessRequest first = mapper.readValue(sample("normal/01.request.json"), PostprocessRequest.class);
		java.util.concurrent.atomic.AtomicInteger calledAi = new java.util.concurrent.atomic.AtomicInteger();
		PostprocessModelStage.PostprocessCaller ai = body -> {
			sentToAi.add(body);
			int n = calledAi.getAndIncrement();
			if (n < failures) {
				throw error;
			}
			byte[] reply = aiResponses.get(n - failures);
			return new a509.sai42.integration.ai.structuring.StructuringPostprocessApiClient.Raw(200, reply, mapper.readTree(reply));
		};
		PostprocessModelStage stage = new PostprocessModelStage((attempt, extraction) -> first, validator, calls, ai,
			request -> NoticeModelSender.Reply.responded(200, modelReplies.get(request.stage())),
			() -> java.util.Optional.of(first.extraction()), (rev, run, request, validated) -> UUID.nameUUIDFromBytes(
				validated.resultContentSha256().getBytes(StandardCharsets.UTF_8)), mapper, java.time.Clock.systemUTC());
		stage.retryWait = waits::add;
		return stage;
	}

	@Test
	void 가운데_구간은_AI_후처리가_잠깐_답하지_않으면_같은_바이트로_다시_불러_이어_간다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		List<byte[]> toAi = new java.util.ArrayList<>();
		List<Long> waits = new java.util.ArrayList<>();
		// 연결 실패(HTTP 상태 없음) 두 번 뒤 정상
		PostprocessModelStage stage = flakyStage(2,
			new a509.sai42.integration.ai.structuring.StructuringApiException(null, "TRANSPORT_ERROR", null, "연결 실패"),
			List.of(sample("normal/01.response.json"), sample("normal/02.response.json"), sample("normal/03.response.json")),
			toAi, Map.of("stage1", gmsResponse("normal/02.request.json", "stage1"),
				"stage2", gmsResponse("normal/03.request.json", "stage2")), waits);

		NoticeStructuringModelStage.Outcome outcome = stage.run(
			new NoticeStructuringModelStage.Attempt(revision, run, lease, UUID.randomUUID()));

		assertThat(outcome.errorCode()).isNull();
		assertThat(outcome.isFinished()).isTrue();
		// 다시 부를 때 같은 바이트를 보내고, 부를 때마다 159 행을 남긴다
		assertThat(toAi).hasSize(5);
		assertThat(toAi.get(1)).isEqualTo(toAi.get(0));
		assertThat(toAi.get(2)).isEqualTo(toAi.get(0));
		assertThat(waits).hasSize(2);
		assertThat(jdbc.queryForList("""
			SELECT call_kind || ':' || call_status FROM notice_structuring_call WHERE processing_run_id = ? ORDER BY call_seq""",
			String.class, run)).containsExactly("AI_POSTPROCESS:UNKNOWN", "AI_POSTPROCESS:UNKNOWN", "AI_POSTPROCESS:RESPONDED",
			"MODEL:RESPONDED", "AI_POSTPROCESS:RESPONDED", "MODEL:RESPONDED", "AI_POSTPROCESS:RESPONDED");
	}

	@Test
	void 가운데_구간은_AI_후처리가_계속_답하지_않으면_정해진_횟수만_다시_부르고_4xx는_다시_부르지_않는다() throws Exception {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run = processingAttempt(revision);
		UUID lease = calls.lease(run, Duration.ofMinutes(5), Instant.now());
		List<byte[]> toAi = new java.util.ArrayList<>();
		PostprocessModelStage down = flakyStage(100,
			new a509.sai42.integration.ai.structuring.StructuringApiException(503, "UNRECOGNIZED_ERROR", null, "503"),
			List.of(), toAi, Map.of(), new java.util.ArrayList<>());

		NoticeStructuringModelStage.Outcome outcome = down.run(
			new NoticeStructuringModelStage.Attempt(revision, run, lease, UUID.randomUUID()));

		assertThat(outcome.errorCode()).isEqualTo(PostprocessModelStage.AI_UNAVAILABLE + ":UNRECOGNIZED_ERROR");
		assertThat(toAi).hasSize(1 + PostprocessModelStage.POSTPROCESS_RETRIES);
		assertThat(jdbc.queryForList("""
			SELECT call_kind || ':' || call_status FROM notice_structuring_call WHERE processing_run_id = ? ORDER BY call_seq""",
			String.class, run)).containsOnly("AI_POSTPROCESS:UNKNOWN").hasSize(3);

		// 4xx(요청이 틀림)는 다시 불러도 같으므로 한 번으로 끝낸다
		UUID revision2 = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID run2 = processingAttempt(revision2);
		UUID lease2 = calls.lease(run2, Duration.ofMinutes(5), Instant.now());
		List<byte[]> toAi2 = new java.util.ArrayList<>();
		PostprocessModelStage rejected = flakyStage(100,
			new a509.sai42.integration.ai.structuring.StructuringApiException(422, "REQUEST_INVALID", false, "422"),
			List.of(), toAi2, Map.of(), new java.util.ArrayList<>());
		assertThat(rejected.run(new NoticeStructuringModelStage.Attempt(revision2, run2, lease2, UUID.randomUUID())).errorCode())
			.isEqualTo("AI_POSTPROCESS_ERROR:REQUEST_INVALID");
		assertThat(toAi2).hasSize(1);
	}

	@Test
	void 가운데_구간은_송신기나_추출_버전이_없으면_쓸_수_없다() throws Exception {
		PostprocessModelStage noSender = new PostprocessModelStage((a, e) -> null, validator, calls, body -> null, null,
			java.util.Optional::empty, (r, u, q, v) -> null, mapper, java.time.Clock.systemUTC());
		assertThat(noSender.available()).isFalse();
	}
}
