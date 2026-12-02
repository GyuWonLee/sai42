package a509.sai42.notice.collection.input;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import a509.sai42.notice.collection.input.LookupInputJudgment.Reason;
import a509.sai42.notice.collection.input.LookupInputJudgment.State;

/**
 * 조건 조회 입력 하나의 상태를 041 기록과 047 재시도 처분으로 판정하는 순수 함수(DB·시각·설정 조회 없음).
 *
 * <p>판정 순서:</p>
 * <ol>
 *   <li>근거 있는 비적용이면 NOT_APPLICABLE. 단 같은 입력에 항목 있는 정상 응답이 있으면 근거와 모순이라 UNDETERMINED.</li>
 *   <li>041 기록이 없으면 NOT_COLLECTED(미조회).</li>
 *   <li>요청 시각이 가장 늦은 기록으로 정한다. 같은 시각의 기록이 여럿이고 상태·total_count·returned_count 중 하나라도 다르면
 *       UNDETERMINED.</li>
 *   <li>IN_PROGRESS → UNDETERMINED(결과를 아직 모름).</li>
 *   <li>SUCCESS_EMPTY: total_count = returned_count = 0일 때만 EMPTY(정상 0건). 건수가 없거나 0이 아니면 UNDETERMINED.</li>
 *   <li>SUCCESS_WITH_DATA: total_count = returned_count &gt; 0일 때만 COLLECTED. 건수가 없거나 returned_count ≤ 0이거나
 *       total_count가 더 작으면 COUNT_MISMATCH, 더 크면(나머지 페이지 미확인) INCOMPLETE_PAGES로 UNDETERMINED.</li>
 *   <li>실패(PROVIDER/HTTP/PARSING/TRANSPORT_ERROR): 047 처분이 RETRY_SCHEDULED면 RETRY_PENDING, NO_FURTHER_RETRY면 FAILED_FINAL,
 *       처분을 모르면 UNDETERMINED. 041에는 재시도 가능 여부가 없다.</li>
 *   <li>그 밖의 call_status → UNDETERMINED.</li>
 * </ol>
 *
 * <p>이 결과는 입력 단위 판정만이다. 품질 단계 집계 순서, FINALIZED 조건, 139·수집 완료 판정에는 연결하지 않는다(미승인, 2026-11-04).
 * 결과코드 03(No Data)은 클라이언트가 실패(PROVIDER_ERROR)로 기록하며 여기서도 정상 0건으로 바꾸지 않는다.</p>
 *
 * <p>041 기록 방식 대조(2026-11-04): {@code ApiCallRecorder}는 {@code returned_count}로 call_status를 정하고(0 → SUCCESS_EMPTY,
 * 1 이상 → SUCCESS_WITH_DATA), {@code total_count}는 원천 응답 값을 그대로(없으면 NULL) 남긴다. 실패 기록은 두 건수가 NULL이다.
 * DB CHECK는 SUCCESS_EMPTY의 returned_count = 0과 SUCCESS_WITH_DATA의 returned_count &gt; 0만 보장하고 total_count는 검사하지 않으므로
 * 여기서 두 건수를 함께 본다.</p>
 */
public final class NoticeLookupInputJudge {

	private static final String IN_PROGRESS = "IN_PROGRESS";
	private static final String SUCCESS_WITH_DATA = "SUCCESS_WITH_DATA";
	private static final String SUCCESS_EMPTY = "SUCCESS_EMPTY";
	private static final Set<String> FAILURES = Set.of("PROVIDER_ERROR", "HTTP_ERROR", "PARSING_ERROR", "TRANSPORT_ERROR");

	private NoticeLookupInputJudge() {
	}

	/**
	 * @param records     이 공고의 이 입력 오퍼레이션 041 기록(순서 무관). 다른 오퍼레이션 기록이 섞이면 거절한다
	 * @param disposition 마지막 실패를 맡은 047 작업의 재시도 처분. 모르면 null
	 */
	public static LookupInputJudgment judge(NoticeLookupInput input, LookupApplicability applicability,
		List<LookupCallRecord> records, RetryDisposition disposition) {
		Objects.requireNonNull(input, "input");
		Objects.requireNonNull(applicability, "applicability");
		Objects.requireNonNull(records, "records");
		for (LookupCallRecord record : records) {
			if (!input.operationName().equals(record.operationName())) {
				throw new IllegalArgumentException("다른 오퍼레이션의 041 기록입니다: " + record.operationName());
			}
		}

		if (applicability instanceof LookupApplicability.NotApplicable notApplicable) {
			return records.stream().filter(record -> SUCCESS_WITH_DATA.equals(record.callStatus())).findFirst()
				.map(record -> result(input, State.UNDETERMINED, Reason.APPLICABILITY_CONTRADICTED, record,
					notApplicable.ruleId()))
				.orElseGet(() -> new LookupInputJudgment(input, State.NOT_APPLICABLE, Reason.EXEMPTION_RULE, null,
					notApplicable.ruleId() + ": " + notApplicable.evidence()));
		}
		if (records.isEmpty()) {
			return new LookupInputJudgment(input, State.NOT_COLLECTED, Reason.NO_CALL_RECORD, null, null);
		}

		LookupCallRecord latest = records.stream().max(Comparator.comparing(LookupCallRecord::requestedAt)).orElseThrow();
		boolean ambiguous = records.stream()
			.filter(record -> record.requestedAt().equals(latest.requestedAt()))
			.anyMatch(record -> !record.callStatus().equals(latest.callStatus())
				|| !Objects.equals(record.totalCount(), latest.totalCount())
				|| !Objects.equals(record.returnedCount(), latest.returnedCount()));
		if (ambiguous) {
			return result(input, State.UNDETERMINED, Reason.AMBIGUOUS_LATEST_RECORD, latest, null);
		}

		String status = latest.callStatus();
		if (IN_PROGRESS.equals(status)) {
			return result(input, State.UNDETERMINED, Reason.CALL_IN_PROGRESS, latest, null);
		}
		if (SUCCESS_EMPTY.equals(status)) {
			Long total = latest.totalCount();
			Long returned = latest.returnedCount();
			if (total == null || returned == null) {
				return result(input, State.UNDETERMINED, Reason.COUNT_MISSING, latest, counts(total, returned));
			}
			if (total != 0 || returned != 0) {
				return result(input, State.UNDETERMINED, Reason.COUNT_MISMATCH, latest, counts(total, returned));
			}
			return result(input, State.EMPTY, Reason.SUCCESS_EMPTY, latest, null);
		}
		if (SUCCESS_WITH_DATA.equals(status)) {
			Long total = latest.totalCount();
			Long returned = latest.returnedCount();
			if (total == null || returned == null) {
				return result(input, State.UNDETERMINED, Reason.COUNT_MISSING, latest, counts(total, returned));
			}
			if (returned <= 0 || total < returned) {
				return result(input, State.UNDETERMINED, Reason.COUNT_MISMATCH, latest, counts(total, returned));
			}
			if (total > returned) {
				return result(input, State.UNDETERMINED, Reason.INCOMPLETE_PAGES, latest, counts(total, returned));
			}
			return result(input, State.COLLECTED, Reason.SUCCESS_WITH_DATA, latest, null);
		}
		if (FAILURES.contains(status)) {
			if (disposition == null) {
				return result(input, State.UNDETERMINED, Reason.RETRY_DISPOSITION_UNKNOWN, latest, status);
			}
			State state = disposition == RetryDisposition.RETRY_SCHEDULED ? State.RETRY_PENDING : State.FAILED_FINAL;
			return result(input, state, Reason.CALL_FAILED, latest, status);
		}
		return result(input, State.UNDETERMINED, Reason.UNKNOWN_CALL_STATUS, latest, status);
	}

	private static String counts(Long total, Long returned) {
		return "total_count=" + total + ", returned_count=" + returned;
	}

	/**
	 * 한 번의 조회(같은 오퍼레이션을 1페이지부터 차례로 받은 1~N개 041 기록)의 전체 응답 확보 판정. 1페이지면 {@link #judge}와 같다.
	 * 여러 페이지면 모두 정상 응답이고 total_count가 모든 페이지에서 같으며 returned_count 합이 total_count와 같을 때만 COLLECTED.
	 * 합이 모자라면 INCOMPLETE_PAGES, 넘치거나 total_count가 페이지마다 다르면 COUNT_MISMATCH, 건수가 없으면 COUNT_MISSING(모두 판정 불가).
	 * 실패 기록이 있으면 그 기록을 처분 없이 판정한다(재시도 처분은 047 몫이라 판정 불가).
	 */
	public static LookupInputJudgment judgeFetch(NoticeLookupInput input, LookupApplicability applicability,
		List<LookupCallRecord> pages) {
		Objects.requireNonNull(pages, "pages");
		if (pages.size() <= 1 || applicability instanceof LookupApplicability.NotApplicable) {
			return judge(input, applicability, pages, null);
		}
		for (LookupCallRecord page : pages) {
			if (!input.operationName().equals(page.operationName())) {
				throw new IllegalArgumentException("다른 오퍼레이션의 041 기록입니다: " + page.operationName());
			}
			if (!SUCCESS_EMPTY.equals(page.callStatus()) && !SUCCESS_WITH_DATA.equals(page.callStatus())) {
				return judge(input, applicability, List.of(page), null);
			}
		}
		LookupCallRecord first = pages.getFirst();
		long sum = 0;
		for (LookupCallRecord page : pages) {
			if (page.totalCount() == null || page.returnedCount() == null) {
				return result(input, State.UNDETERMINED, Reason.COUNT_MISSING, page,
					counts(page.totalCount(), page.returnedCount()));
			}
			if (!page.totalCount().equals(first.totalCount())) {
				return result(input, State.UNDETERMINED, Reason.COUNT_MISMATCH, page,
					"페이지마다 total_count가 다름: " + first.totalCount() + ", " + page.totalCount());
			}
			sum += page.returnedCount();
		}
		long total = first.totalCount();
		if (sum < total) {
			return result(input, State.UNDETERMINED, Reason.INCOMPLETE_PAGES, first, counts(total, sum));
		}
		if (sum > total || total == 0) {
			return result(input, State.UNDETERMINED, Reason.COUNT_MISMATCH, first, counts(total, sum));
		}
		return result(input, State.COLLECTED, Reason.SUCCESS_WITH_DATA, first, null);
	}

	private static LookupInputJudgment result(NoticeLookupInput input, State state, Reason reason,
		LookupCallRecord basis, String detail) {
		return new LookupInputJudgment(input, state, reason, basis.apiCallId(), detail);
	}
}
