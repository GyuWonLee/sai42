package a509.sai42.common.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

@IntegrationTest
class CommonMigrationTest {

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Test
	void 인증키가_포함된_요청_파라미터는_api_call에_저장할_수_없다() {
		assertThatThrownBy(() -> insertApiCall("{\"serviceKey\":\"secret\",\"pageNo\":1}"))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("ck_api_call_no_secret_params");
	}

	@Test
	void 수정하면_updated_at이_갱신된다() {
		UUID id = insertApiCall("{\"pageNo\":1}");
		Instant before = jdbcTemplate.queryForObject("SELECT updated_at FROM api_call WHERE id = ?", Instant.class, id);

		jdbcTemplate.update("UPDATE api_call SET api_result_code = '00' WHERE id = ?", id);

		Instant after = jdbcTemplate.queryForObject("SELECT updated_at FROM api_call WHERE id = ?", Instant.class, id);
		assertThat(after).isAfter(before);
	}

	@Test
	void 같은_범위의_멱등_키는_한_번만_저장된다() {
		UUID callerId = UUID.randomUUID();
		insertIdempotencyKey(callerId, "key-1");

		assertThatThrownBy(() -> insertIdempotencyKey(callerId, "key-1"))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	private UUID insertApiCall(String requestParamsJson) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
				                      mapping_version, policy_version, request_params_json, request_scope_json,
				                      requested_at, call_status, response_availability, response_metadata_json)
				VALUES (?, 'NTS', 'nts-businessman', 'status', 'v1', 'v1', 'v1', 'v1', ?::jsonb, '{}'::jsonb,
				        ?, 'IN_PROGRESS', 'NOT_STORED', '{}'::jsonb)
				""", id, requestParamsJson, Timestamp.from(Instant.now()));
		return id;
	}

	private void insertIdempotencyKey(UUID callerId, String key) {
		jdbcTemplate.update("""
				INSERT INTO idempotency_keys (id, caller_id, http_method, normalized_path, idempotency_key,
				                              request_hash, operation_status)
				VALUES (?, ?, 'POST', '/api/v1/auth/signup', ?, 'hash', 'PROCESSING')
				""", UUID.randomUUID(), callerId, key);
	}
}
