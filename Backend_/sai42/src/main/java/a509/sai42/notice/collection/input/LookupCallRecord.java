package a509.sai42.notice.collection.input;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 판정에 쓰는 041 {@code api_call} 한 행의 값(이 공고·이 오퍼레이션으로 걸러진 행). DB 조회·필터링은 호출자 책임이다.
 *
 * @param callStatus    041 {@code call_status}(d_call_status) 원문
 * @param totalCount    041 {@code total_count}. 없으면 null
 * @param returnedCount 041 {@code returned_count}. 없으면 null
 */
public record LookupCallRecord(UUID apiCallId, String operationName, String callStatus, Long totalCount,
							   Long returnedCount, Instant requestedAt) {

	public LookupCallRecord {
		Objects.requireNonNull(apiCallId, "apiCallId");
		Objects.requireNonNull(operationName, "operationName");
		Objects.requireNonNull(callStatus, "callStatus");
		Objects.requireNonNull(requestedAt, "requestedAt");
	}
}
