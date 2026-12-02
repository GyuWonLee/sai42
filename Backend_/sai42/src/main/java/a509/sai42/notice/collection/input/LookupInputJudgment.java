package a509.sai42.notice.collection.input;

import java.util.Objects;
import java.util.UUID;

/**
 * 조건 조회 입력 하나의 상태 판정 결과. 품질 단계 값(d_stage_status)이나 FINALIZED 조건이 아니며, 그 집계는 별도 계약이다.
 *
 * @param basisApiCallId 판정 근거가 된 041 행. 미조회·비적용이면 null
 * @param detail         사유 보충(비적용 근거·불일치 값 등). 없으면 null
 */
public record LookupInputJudgment(NoticeLookupInput input, State state, Reason reason, UUID basisApiCallId,
								  String detail) {

	public LookupInputJudgment {
		Objects.requireNonNull(input, "input");
		Objects.requireNonNull(state, "state");
		Objects.requireNonNull(reason, "reason");
	}

	public enum State {
		/** 정상 응답, 항목 있음(전체 건수 = 받은 건수) */
		COLLECTED,
		/** 정상 응답 0건(SUCCESS_EMPTY, totalCount 0). 미조회와 다르다 */
		EMPTY,
		/** 이 공고·오퍼레이션의 041 기록이 없다 */
		NOT_COLLECTED,
		/** 마지막 호출이 실패했고 047이 재시도 대기다 */
		RETRY_PENDING,
		/** 마지막 호출이 실패했고 047이 더 재시도하지 않는다 */
		FAILED_FINAL,
		/** 승인된 규칙 근거가 있는 비적용 */
		NOT_APPLICABLE,
		/** 041 기록(과 넘겨받은 값)만으로 정할 수 없다 */
		UNDETERMINED
	}

	public enum Reason {
		SUCCESS_WITH_DATA,
		SUCCESS_EMPTY,
		NO_CALL_RECORD,
		CALL_FAILED,
		EXEMPTION_RULE,
		/** 마지막 호출이 아직 IN_PROGRESS */
		CALL_IN_PROGRESS,
		/** 같은 요청 시각의 마지막 기록이 여럿이고 상태·total_count·returned_count 중 하나라도 다르다 */
		AMBIGUOUS_LATEST_RECORD,
		/** 실패 기록인데 047 재시도 처분을 넘겨받지 않았다 */
		RETRY_DISPOSITION_UNKNOWN,
		/** 성공 기록인데 total_count 또는 returned_count가 없다(원천이 totalCount를 주지 않으면 041 total_count는 NULL) */
		COUNT_MISSING,
		/** 성공 기록의 total_count가 returned_count보다 크다(나머지 페이지 미확인) */
		INCOMPLETE_PAGES,
		/** 성공 기록의 건수가 상태와 맞지 않는다(SUCCESS_EMPTY인데 어느 건수든 0이 아님, SUCCESS_WITH_DATA인데 returned_count ≤ 0 또는 total_count < returned_count) */
		COUNT_MISMATCH,
		/** d_call_status에 없는 값 */
		UNKNOWN_CALL_STATUS,
		/** 비적용 근거가 있는데 같은 입력에 항목 있는 정상 응답이 있다 */
		APPLICABILITY_CONTRADICTED
	}
}
