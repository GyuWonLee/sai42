package a509.sai42.notice.collection.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.collection.input.LookupApplicability.NotApplicable;
import a509.sai42.notice.collection.input.LookupInputJudgment.Reason;
import a509.sai42.notice.collection.input.LookupInputJudgment.State;

/**
 * 조건 조회 입력 상태 판정 규칙. 실호출 고정 자료로 만든 사례는 {@code NoticeConditionApiClientTest}에 있다.
 */
class NoticeLookupInputJudgeTest {

	private static final NoticeLookupInput INPUT = NoticeLookupInput.LICENSE_LIMIT;
	private static final LookupApplicability REQUIRED = LookupApplicability.v1(INPUT);
	private static final Instant T = Instant.parse("2026-11-04T01:00:00Z");

	@Test
	void v1은_모든_조건_조회를_조회_필요로_둔다() {
		for (NoticeLookupInput input : NoticeLookupInput.values()) {
			assertThat(LookupApplicability.v1(input)).isEqualTo(
				new LookupApplicability.Required(LookupApplicability.NO_CONFIRMED_EXEMPTION_RULE));
		}
	}

	@Test
	void 기록이_없으면_미조회다() {
		LookupInputJudgment judgment = judge(List.of(), null);

		assertThat(judgment.state()).isEqualTo(State.NOT_COLLECTED);
		assertThat(judgment.reason()).isEqualTo(Reason.NO_CALL_RECORD);
		assertThat(judgment.basisApiCallId()).isNull();
	}

	@Test
	void 정상_0건은_미조회와_구분한다() {
		LookupCallRecord empty = record("SUCCESS_EMPTY", 0L, 0L, T);

		LookupInputJudgment judgment = judge(List.of(empty), null);

		assertThat(judgment.state()).isEqualTo(State.EMPTY);
		assertThat(judgment.basisApiCallId()).isEqualTo(empty.apiCallId());
	}

	@Test
	void 항목_있는_정상_응답은_전체_건수를_다_받았을_때만_수집됨이다() {
		assertThat(judge(List.of(record("SUCCESS_WITH_DATA", 2L, 2L, T)), null).state()).isEqualTo(State.COLLECTED);

		LookupInputJudgment partial = judge(List.of(record("SUCCESS_WITH_DATA", 12L, 10L, T)), null);
		assertThat(partial.state()).isEqualTo(State.UNDETERMINED);
		assertThat(partial.reason()).isEqualTo(Reason.INCOMPLETE_PAGES);
	}

	@Test
	void 건수가_없거나_서로_맞지_않으면_판정_불가다() {
		assertThat(judge(List.of(record("SUCCESS_WITH_DATA", null, 1L, T)), null).reason()).isEqualTo(Reason.COUNT_MISSING);
		assertThat(judge(List.of(record("SUCCESS_WITH_DATA", 1L, 3L, T)), null).reason()).isEqualTo(Reason.COUNT_MISMATCH);
		assertThat(judge(List.of(record("SUCCESS_EMPTY", null, 0L, T)), null).reason()).isEqualTo(Reason.COUNT_MISSING);
		LookupInputJudgment emptyWithTotal = judge(List.of(record("SUCCESS_EMPTY", 5L, 0L, T)), null);
		assertThat(emptyWithTotal.state()).isEqualTo(State.UNDETERMINED);
		assertThat(emptyWithTotal.reason()).isEqualTo(Reason.COUNT_MISMATCH);
	}

	@Test
	void 정상_0건은_두_건수가_모두_0일_때만_항목_있음은_두_건수가_같은_양수일_때만_인정한다() {
		assertThat(judge(List.of(record("SUCCESS_EMPTY", 0L, null, T)), null).reason()).isEqualTo(Reason.COUNT_MISSING);
		assertThat(judge(List.of(record("SUCCESS_EMPTY", 0L, 1L, T)), null).reason()).isEqualTo(Reason.COUNT_MISMATCH);
		assertThat(judge(List.of(record("SUCCESS_WITH_DATA", 1L, null, T)), null).reason()).isEqualTo(Reason.COUNT_MISSING);
		assertThat(judge(List.of(record("SUCCESS_WITH_DATA", 0L, 0L, T)), null).reason()).isEqualTo(Reason.COUNT_MISMATCH);
		assertThat(judge(List.of(record("SUCCESS_WITH_DATA", 3L, 0L, T)), null).reason()).isEqualTo(Reason.COUNT_MISMATCH);
		assertThat(judge(List.of(record("SUCCESS_WITH_DATA", 1L, 1L, T)), null).state()).isEqualTo(State.COLLECTED);
	}

	@Test
	void 같은_요청_시각의_기록은_상태가_같아도_건수가_다르면_판정_불가이고_모두_같으면_그대로_판정한다() {
		LookupInputJudgment differentTotal = judge(List.of(record("SUCCESS_WITH_DATA", 2L, 2L, T),
			record("SUCCESS_WITH_DATA", 3L, 2L, T)), null);
		assertThat(differentTotal.reason()).isEqualTo(Reason.AMBIGUOUS_LATEST_RECORD);
		LookupInputJudgment differentReturned = judge(List.of(record("SUCCESS_WITH_DATA", 2L, 2L, T),
			record("SUCCESS_WITH_DATA", 2L, 1L, T)), null);
		assertThat(differentReturned.reason()).isEqualTo(Reason.AMBIGUOUS_LATEST_RECORD);
		LookupInputJudgment nullVersusValue = judge(List.of(record("SUCCESS_EMPTY", 0L, 0L, T),
			record("SUCCESS_EMPTY", null, 0L, T)), null);
		assertThat(nullVersusValue.reason()).isEqualTo(Reason.AMBIGUOUS_LATEST_RECORD);

		LookupInputJudgment duplicated = judge(List.of(record("SUCCESS_EMPTY", 0L, 0L, T),
			record("SUCCESS_EMPTY", 0L, 0L, T)), null);
		assertThat(duplicated.state()).isEqualTo(State.EMPTY);
	}

	@Test
	void 실패는_047_처분에_따라_재시도_중과_최종_실패로_나누고_처분을_모르면_판정_불가다() {
		for (String failure : List.of("PROVIDER_ERROR", "HTTP_ERROR", "PARSING_ERROR", "TRANSPORT_ERROR")) {
			List<LookupCallRecord> records = List.of(record(failure, null, null, T));

			assertThat(judge(records, RetryDisposition.RETRY_SCHEDULED).state()).as(failure).isEqualTo(State.RETRY_PENDING);
			assertThat(judge(records, RetryDisposition.NO_FURTHER_RETRY).state()).as(failure).isEqualTo(State.FAILED_FINAL);
			LookupInputJudgment unknown = judge(records, null);
			assertThat(unknown.state()).as(failure).isEqualTo(State.UNDETERMINED);
			assertThat(unknown.reason()).isEqualTo(Reason.RETRY_DISPOSITION_UNKNOWN);
			assertThat(unknown.detail()).isEqualTo(failure);
		}
	}

	@Test
	void 마지막_요청_기록으로_정한다() {
		LookupCallRecord failed = record("TRANSPORT_ERROR", null, null, T);
		LookupCallRecord succeeded = record("SUCCESS_EMPTY", 0L, 0L, T.plusSeconds(600));

		LookupInputJudgment recovered = judge(List.of(succeeded, failed), null);
		assertThat(recovered.state()).isEqualTo(State.EMPTY);
		assertThat(recovered.basisApiCallId()).isEqualTo(succeeded.apiCallId());

		LookupCallRecord failedLater = record("HTTP_ERROR", null, null, T.plusSeconds(1200));
		assertThat(judge(List.of(succeeded, failedLater), RetryDisposition.RETRY_SCHEDULED).state())
			.isEqualTo(State.RETRY_PENDING);
	}

	@Test
	void 진행_중_기록_같은_시각의_다른_결과_모르는_상태값은_판정_불가다() {
		assertThat(judge(List.of(record("IN_PROGRESS", null, null, T)), RetryDisposition.NO_FURTHER_RETRY).reason())
			.isEqualTo(Reason.CALL_IN_PROGRESS);
		assertThat(judge(List.of(record("SUCCESS_EMPTY", 0L, 0L, T), record("HTTP_ERROR", null, null, T)),
			RetryDisposition.NO_FURTHER_RETRY).reason()).isEqualTo(Reason.AMBIGUOUS_LATEST_RECORD);
		assertThat(judge(List.of(record("NO_DATA", null, null, T)), null).reason()).isEqualTo(Reason.UNKNOWN_CALL_STATUS);
	}

	@Test
	void 근거_있는_비적용은_비적용이고_항목_있는_정상_응답과_모순되면_판정_불가다() {
		NotApplicable exempt = new NotApplicable("rule-x", "field=value");

		LookupInputJudgment notApplicable = NoticeLookupInputJudge.judge(INPUT, exempt, List.of(), null);
		assertThat(notApplicable.state()).isEqualTo(State.NOT_APPLICABLE);
		assertThat(notApplicable.detail()).isEqualTo("rule-x: field=value");

		LookupCallRecord withData = record("SUCCESS_WITH_DATA", 1L, 1L, T);
		LookupInputJudgment contradicted = NoticeLookupInputJudge.judge(INPUT, exempt, List.of(withData), null);
		assertThat(contradicted.state()).isEqualTo(State.UNDETERMINED);
		assertThat(contradicted.reason()).isEqualTo(Reason.APPLICABILITY_CONTRADICTED);
		assertThat(contradicted.basisApiCallId()).isEqualTo(withData.apiCallId());
	}

	@Test
	void 비적용_근거는_규칙과_원천_값이_모두_있어야_한다() {
		assertThatThrownBy(() -> new NotApplicable(" ", "field=value")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new NotApplicable("rule-x", null)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 여러_페이지는_전체_건수가_같고_반환_합이_전체_건수와_같을_때만_수집됨이다() {
		LookupCallRecord p1 = record("SUCCESS_WITH_DATA", 3L, 2L, T);
		LookupCallRecord p2 = record("SUCCESS_WITH_DATA", 3L, 1L, T.plusSeconds(1));
		assertThat(NoticeLookupInputJudge.judgeFetch(INPUT, REQUIRED, List.of(p1, p2)).state()).isEqualTo(State.COLLECTED);

		assertThat(NoticeLookupInputJudge.judgeFetch(INPUT, REQUIRED, List.of(p1)).reason())
			.isEqualTo(Reason.INCOMPLETE_PAGES);
		assertThat(NoticeLookupInputJudge.judgeFetch(INPUT, REQUIRED,
			List.of(record("SUCCESS_WITH_DATA", 4L, 2L, T), record("SUCCESS_WITH_DATA", 4L, 1L, T))).reason())
			.isEqualTo(Reason.INCOMPLETE_PAGES);
		assertThat(NoticeLookupInputJudge.judgeFetch(INPUT, REQUIRED,
			List.of(p1, record("SUCCESS_WITH_DATA", 2L, 1L, T))).reason()).isEqualTo(Reason.COUNT_MISMATCH);
		assertThat(NoticeLookupInputJudge.judgeFetch(INPUT, REQUIRED,
			List.of(p1, record("SUCCESS_WITH_DATA", 3L, 2L, T))).reason()).isEqualTo(Reason.COUNT_MISMATCH);
		assertThat(NoticeLookupInputJudge.judgeFetch(INPUT, REQUIRED,
			List.of(p1, record("SUCCESS_WITH_DATA", null, 1L, T))).reason()).isEqualTo(Reason.COUNT_MISSING);
		// 실패 페이지가 섞이면 처분 없이 판정 불가, 기록 없음은 미조회
		assertThat(NoticeLookupInputJudge.judgeFetch(INPUT, REQUIRED,
			List.of(p1, record("HTTP_ERROR", null, null, T))).reason()).isEqualTo(Reason.RETRY_DISPOSITION_UNKNOWN);
		assertThat(NoticeLookupInputJudge.judgeFetch(INPUT, REQUIRED, List.of()).state()).isEqualTo(State.NOT_COLLECTED);
	}

	@Test
	void 다른_오퍼레이션_기록이_섞이면_거절한다() {
		LookupCallRecord other = new LookupCallRecord(UUID.randomUUID(),
			NoticeLookupInput.BASIS_AMOUNT.operationName(), "SUCCESS_EMPTY", 0L, 0L, T);

		assertThatThrownBy(() -> judge(List.of(other), null)).isInstanceOf(IllegalArgumentException.class);
	}

	private static LookupInputJudgment judge(List<LookupCallRecord> records, RetryDisposition disposition) {
		return NoticeLookupInputJudge.judge(INPUT, REQUIRED, records, disposition);
	}

	private static LookupCallRecord record(String status, Long total, Long returned, Instant requestedAt) {
		return new LookupCallRecord(UUID.randomUUID(), INPUT.operationName(), status, total, returned, requestedAt);
	}
}
