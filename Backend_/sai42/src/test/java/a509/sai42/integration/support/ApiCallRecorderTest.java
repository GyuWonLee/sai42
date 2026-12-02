package a509.sai42.integration.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.integration.support.ApiCallOutcome.Failure;
import a509.sai42.integration.support.ApiCallOutcome.FailureType;
import a509.sai42.integration.support.ApiCallOutcome.StoredResponse;
import a509.sai42.integration.support.ApiCallOutcome.Success;
import a509.sai42.support.IntegrationTest;

@IntegrationTest
class ApiCallRecorderTest {

	@Autowired
	ApiCallRecorder recorder;

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Test
	void 인증키를_뺀_요청으로_진행_중_기록을_남긴다() {
		UUID id = recorder.start(ApiCallRequest.of("NTS", "nts-businessman", "status",
			Map.of("serviceKey", "secret", "b_no", "1234567890"), Map.of("bizno", "1234567890")));

		Map<String, Object> row = row(id);
		assertThat(row.get("call_status")).isEqualTo("IN_PROGRESS");
		assertThat(row.get("request_params_json").toString()).contains("b_no").doesNotContain("secret");
		assertThat(row.get("completed_at")).isNull();
	}

	@Test
	void 성공_0건은_SUCCESS_EMPTY_원문은_마스킹_후_해시와_함께_보관한다() {
		UUID empty = start();
		recorder.complete(empty, new Success(200, "00", "NORMAL SERVICE", 0L, 0, null));
		assertThat(row(empty).get("call_status")).isEqualTo("SUCCESS_EMPTY");
		assertThat(row(empty).get("response_availability")).isEqualTo("NOT_STORED");

		UUID withData = start();
		Instant retention = Instant.now().plus(30, ChronoUnit.DAYS);
		recorder.complete(withData, new Success(200, "00", null, 1L, 1,
			new StoredResponse("xml", "<url>?serviceKey=abc</url>", retention)));
		Map<String, Object> row = row(withData);
		assertThat(row.get("call_status")).isEqualTo("SUCCESS_WITH_DATA");
		assertThat(row.get("response_availability")).isEqualTo("AVAILABLE");
		assertThat(row.get("response_text")).isEqualTo("<url>?serviceKey=****</url>");
		assertThat(row.get("response_hash")).isNotNull();
	}

	@Test
	void 실패는_오류_유형과_마스킹된_메시지로_기록한다() {
		UUID id = start();

		recorder.complete(id, new Failure(FailureType.TRANSPORT_ERROR, null, null, null, "ResourceAccessException",
			"I/O error on GET request for https://apis.data.go.kr/x?serviceKey=abc"));

		Map<String, Object> row = row(id);
		assertThat(row.get("call_status")).isEqualTo("TRANSPORT_ERROR");
		assertThat(row.get("error_message").toString()).contains("serviceKey=****").doesNotContain("abc");
	}

	@Test
	void 종료된_호출의_결과는_다시_기록할_수_없다() {
		UUID id = start();
		recorder.complete(id, new Success(200, "00", null, 0L, 0, null));

		assertThatThrownBy(() -> recorder.complete(id, new Success(200, "00", null, 1L, 1, null)))
			.isInstanceOf(IllegalStateException.class);
		assertThat(row(id).get("call_status")).isEqualTo("SUCCESS_EMPTY");
	}

	@Test
	void 업무_트랜잭션이_롤백돼도_호출_기록은_남는다() {
		UUID[] id = new UUID[1];
		transactionTemplate.executeWithoutResult(status -> {
			id[0] = start();
			status.setRollbackOnly();
		});

		assertThat(row(id[0])).isNotNull();
	}

	@Test
	void 보관한_원문만_삭제하고_이력은_남긴다() {
		UUID id = start();
		recorder.complete(id, new Success(200, "00", null, 1L, 1,
			new StoredResponse("json", "{\"items\":[1]}", Instant.now().plus(1, ChronoUnit.DAYS))));

		assertThat(recorder.discardResponse(id)).isTrue();

		Map<String, Object> row = row(id);
		assertThat(row.get("response_availability")).isEqualTo("DELETED");
		assertThat(row.get("response_text")).isNull();
		assertThat(row.get("call_status")).isEqualTo("SUCCESS_WITH_DATA");
		assertThat(recorder.discardResponse(id)).isFalse();
	}

	private UUID start() {
		return recorder.start(ApiCallRequest.of("G2B", "UsrInfoService02", "getPrcrmntCorpBasicInfo02",
			Map.of("bizno", "1234567890"), Map.of()));
	}

	private Map<String, Object> row(UUID id) {
		return jdbcTemplate.queryForMap("SELECT * FROM api_call WHERE id = ?", id);
	}
}
