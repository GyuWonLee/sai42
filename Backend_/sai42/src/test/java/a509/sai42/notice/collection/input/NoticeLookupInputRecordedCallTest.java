package a509.sai42.notice.collection.input;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.integration.support.ApiCallOutcome.Failure;
import a509.sai42.integration.support.ApiCallOutcome.FailureType;
import a509.sai42.integration.support.ApiCallOutcome.Success;
import a509.sai42.integration.support.ApiCallRecorder;
import a509.sai42.integration.support.ApiCallRequest;
import a509.sai42.notice.collection.input.LookupInputJudgment.Reason;
import a509.sai42.notice.collection.input.LookupInputJudgment.State;
import a509.sai42.support.IntegrationTest;

/**
 * 실제 041 기록기({@link ApiCallRecorder})가 남긴 행을 그대로 읽어 판정한다. 기록 방식(returned_count로 call_status 결정,
 * total_count는 원천 값 또는 NULL, 실패는 두 건수 NULL)과 판정 규칙이 맞는지 확인하는 대조 테스트다.
 */
@IntegrationTest
class NoticeLookupInputRecordedCallTest {

	private static final NoticeLookupInput INPUT = NoticeLookupInput.PARTICIPATION_REGION;

	@Autowired
	ApiCallRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 정상_0건_기록은_정상_0건이다() {
		UUID id = recorded(new Success(200, "00", "정상", 0L, 0, null));

		assertThat(row(id).callStatus()).isEqualTo("SUCCESS_EMPTY");
		assertThat(judge(id, null).state()).isEqualTo(State.EMPTY);
	}

	@Test
	void 전체_건수만큼_받은_기록은_수집됨이고_원천이_전체_건수를_주지_않은_기록은_판정_불가다() {
		UUID complete = recorded(new Success(200, "00", "정상", 1L, 1, null));
		UUID withoutTotal = recorded(new Success(200, "00", "정상", null, 1, null));
		UUID partial = recorded(new Success(200, "00", "정상", 15L, 10, null));

		assertThat(judge(complete, null).state()).isEqualTo(State.COLLECTED);
		assertThat(row(withoutTotal).totalCount()).isNull();
		assertThat(judge(withoutTotal, null).reason()).isEqualTo(Reason.COUNT_MISSING);
		assertThat(judge(partial, null).reason()).isEqualTo(Reason.INCOMPLETE_PAGES);
	}

	@Test
	void 실패_기록은_건수가_없고_047_처분으로만_재시도_중과_최종_실패가_갈린다() {
		UUID id = recorded(new Failure(FailureType.TRANSPORT_ERROR, null, null, null, "SocketTimeoutException", "timeout"));

		LookupCallRecord row = row(id);
		assertThat(row.callStatus()).isEqualTo("TRANSPORT_ERROR");
		assertThat(row.totalCount()).isNull();
		assertThat(row.returnedCount()).isNull();
		assertThat(judge(id, RetryDisposition.RETRY_SCHEDULED).state()).isEqualTo(State.RETRY_PENDING);
		assertThat(judge(id, RetryDisposition.NO_FURTHER_RETRY).state()).isEqualTo(State.FAILED_FINAL);
		assertThat(judge(id, null).reason()).isEqualTo(Reason.RETRY_DISPOSITION_UNKNOWN);
	}

	@Test
	void 시작만_기록된_호출은_판정_불가다() {
		UUID id = recorder.start(request());

		assertThat(judge(id, RetryDisposition.NO_FURTHER_RETRY).reason()).isEqualTo(Reason.CALL_IN_PROGRESS);
	}

	private UUID recorded(a509.sai42.integration.support.ApiCallOutcome outcome) {
		UUID id = recorder.start(request());
		recorder.complete(id, outcome);
		return id;
	}

	private static ApiCallRequest request() {
		return ApiCallRequest.of("G2B", "BidPublicInfoService", INPUT.operationName(),
			Map.of("inqryDiv", "2", "bidNtceNo", "R26TEST" + UUID.randomUUID().toString().substring(0, 6),
				"bidNtceOrd", "000"), Map.of());
	}

	private LookupInputJudgment judge(UUID id, RetryDisposition disposition) {
		return NoticeLookupInputJudge.judge(INPUT, LookupApplicability.v1(INPUT), List.of(row(id)), disposition);
	}

	private LookupCallRecord row(UUID id) {
		return jdbc.queryForObject("""
			SELECT id, operation_name, call_status, total_count, returned_count, requested_at FROM api_call WHERE id = ?
			""", (rs, n) -> new LookupCallRecord(rs.getObject("id", UUID.class), rs.getString("operation_name"),
			rs.getString("call_status"), rs.getObject("total_count", Long.class),
			rs.getObject("returned_count", Long.class), rs.getTimestamp("requested_at").toInstant()), id);
	}
}
