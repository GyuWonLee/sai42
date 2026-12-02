package a509.sai42.notice.collection.input;

/**
 * 실패한 조회를 맡은 047 수집 작업의 재시도 처분. 041에는 재시도 가능 여부가 없으므로 호출자가 047 상태에서 읽어 넘긴다.
 * 재시도 한도·대기 시간은 047({@code max_attempts}·{@code next_retry_at})과 설정에 있고 이 판정은 그 값을 정하지 않는다.
 * 넘기지 않으면(null) 판정 불가다.
 */
public enum RetryDisposition {

	/** 047이 재시도 대기(QUEUED, next_retry_at 있음)다. */
	RETRY_SCHEDULED,

	/** 047이 더 재시도하지 않는다(FAILED: 재시도 불가 오류 또는 시도 수 소진). */
	NO_FURTHER_RETRY
}
