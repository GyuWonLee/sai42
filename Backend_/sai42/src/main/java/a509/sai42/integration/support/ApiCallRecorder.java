package a509.sai42.integration.support;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.logging.SensitiveDataMasker;
import a509.sai42.integration.support.ApiCallOutcome.Failure;
import a509.sai42.integration.support.ApiCallOutcome.StoredResponse;
import a509.sai42.integration.support.ApiCallOutcome.Success;
import tools.jackson.databind.json.JsonMapper;

/**
 * 외부 API 호출 이력(ERD 041 api_call) 공통 기록기. `company`·`notice` 모듈이 함께 쓴다.
 *
 * - 시작·결과 기록은 각각 별도 트랜잭션으로 바로 커밋한다. 업무 트랜잭션이 롤백돼도 호출 사실은 남는다.
 * - 041 불변 트리거(서비스 구현): 결과는 IN_PROGRESS 행에만 한 번 기록하고, 삭제 메서드는 두지 않는다.
 *   종료 후 허용되는 변경은 보관 기한이 지난 원문 삭제(discardResponse) 하나뿐이다.
 * - 요청 파라미터에서 인증키를 빼고, 메시지·원문은 마스킹해 저장한다.
 *
 * <pre>
 * UUID callId = apiCallRecorder.start(ApiCallRequest.of("NTS", "nts-businessman", "status", params, scope));
 * try {
 *     ... 호출·해석 ...
 *     apiCallRecorder.complete(callId, new ApiCallOutcome.Success(200, "OK", null, 1L, 1, null));
 * } catch (...) {
 *     apiCallRecorder.complete(callId, new ApiCallOutcome.Failure(TRANSPORT_ERROR, null, null, null, "TIMEOUT", message));
 * }
 * </pre>
 */
@Component
public class ApiCallRecorder {

	private static final String HASH_ALGORITHM = "SHA-256";

	private final JdbcTemplate jdbcTemplate;
	private final TransactionTemplate newTransaction;
	private final SensitiveDataMasker masker;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	public ApiCallRecorder(JdbcTemplate jdbcTemplate, PlatformTransactionManager transactionManager,
		SensitiveDataMasker masker, JsonMapper jsonMapper, Clock clock) {
		this.jdbcTemplate = jdbcTemplate;
		this.newTransaction = new TransactionTemplate(transactionManager);
		this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.masker = masker;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	public UUID start(ApiCallRequest request) {
		UUID id = IdGenerator.newId();
		newTransaction.executeWithoutResult(status -> jdbcTemplate.update("""
				INSERT INTO api_call (id, external_api_sync_job_id, source_system, service_name, operation_name,
				                      schema_version, adapter_version, mapping_version, policy_version,
				                      request_params_json, request_scope_json, requested_at,
				                      call_status, response_availability, response_metadata_json)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, 'IN_PROGRESS', 'NOT_STORED', '{}'::jsonb)
				""",
			id, request.syncJobId(), request.sourceSystem(), request.serviceName(), request.operationName(),
			request.versions().schema(), request.versions().adapter(), request.versions().mapping(),
			request.versions().policy(),
			toJson(masker.withoutSensitiveParams(request.requestParams())),
			toJson(masker.withoutSensitiveParams(request.requestScope())),
			Timestamp.from(now())));
		return id;
	}

	public void complete(UUID callId, ApiCallOutcome outcome) {
		switch (outcome) {
			case Success success -> recordSuccess(callId, success);
			case Failure failure -> recordFailure(callId, failure);
		}
	}

	/**
	 * 보관 기한이 지난 원문만 지운다(ERD 041 경로 B). 호출 이력 메타데이터는 남는다.
	 */
	public boolean discardResponse(UUID callId) {
		Integer updated = newTransaction.execute(status -> jdbcTemplate.update("""
				UPDATE api_call
				SET response_text = NULL, response_object_uri = NULL,
				    response_availability = 'DELETED', response_deleted_at = ?
				WHERE id = ? AND call_status <> 'IN_PROGRESS' AND response_availability = 'AVAILABLE'
				""", Timestamp.from(now()), callId));
		return updated != null && updated == 1;
	}

	private void recordSuccess(UUID callId, Success success) {
		String callStatus = success.returnedCount() == 0 ? "SUCCESS_EMPTY" : "SUCCESS_WITH_DATA";
		StoredResponse response = success.response();
		String responseText = response == null ? null : masker.maskText(response.text());
		String responseHash = responseText == null ? null : sha256(responseText);
		Map<String, Object> metadata = responseHash == null ? Map.of() : Map.of("hash_algorithm", HASH_ALGORITHM);

		updateResult(callId, callStatus, success.httpStatus(), success.apiResultCode(),
			masker.maskText(success.apiResultMessage()), success.totalCount(), success.returnedCount(), null, null,
			response == null ? null : response.format(), responseText, responseHash,
			responseText == null ? "NOT_STORED" : "AVAILABLE",
			response == null ? null : response.retentionUntil(), metadata);
	}

	private void recordFailure(UUID callId, Failure failure) {
		updateResult(callId, failure.type().name(), failure.httpStatus(), failure.apiResultCode(),
			masker.maskText(failure.apiResultMessage()), null, null, failure.errorCode(),
			masker.maskText(failure.errorMessage()), null, null, null, "NOT_STORED", null, Map.of());
	}

	private void updateResult(UUID callId, String callStatus, Integer httpStatus, String apiResultCode,
		String apiResultMessage, Long totalCount, Long returnedCount, String errorCode, String errorMessage,
		String responseFormat, String responseText, String responseHash, String responseAvailability,
		Instant retentionUntil, Map<String, Object> metadata) {
		Integer updated = newTransaction.execute(status -> jdbcTemplate.update("""
				UPDATE api_call
				SET call_status = ?, completed_at = ?, http_status = ?, api_result_code = ?, api_result_message = ?,
				    total_count = ?, returned_count = ?, error_code = ?, error_message = ?,
				    response_format = ?, response_text = ?, response_hash = ?, response_availability = ?,
				    retention_until = ?, response_metadata_json = ?::jsonb
				WHERE id = ? AND call_status = 'IN_PROGRESS'
				""",
			callStatus, Timestamp.from(now()), httpStatus, apiResultCode, apiResultMessage, totalCount, returnedCount,
			errorCode, errorMessage, responseFormat, responseText, responseHash, responseAvailability,
			retentionUntil == null ? null : Timestamp.from(retentionUntil), toJson(metadata), callId));
		if (updated == null || updated != 1) {
			throw new IllegalStateException("진행 중인 호출 기록이 아닙니다. 종료된 호출 결과는 바꿀 수 없습니다: " + callId);
		}
	}

	private Instant now() {
		return Instant.now(clock).truncatedTo(ChronoUnit.MICROS);
	}

	private String toJson(Map<String, ?> value) {
		return jsonMapper.writeValueAsString(value);
	}

	private static String sha256(String text) {
		try {
			byte[] digest = MessageDigest.getInstance(HASH_ALGORITHM).digest(text.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
