package a509.sai42.collection;

import java.util.Map;
import java.util.UUID;

/**
 * 작업자가 가져간 기업 수집 작업(ERD 047, job_type COMPANY) 한 건.
 *
 * @param connectionId 046 기업·출처 연결
 * @param scope        수집 범위(scope_json). 등록 후 바뀌지 않는다
 * @param checkpoint   진행 위치(checkpoint_json). 쪽·기간 단위로 옮긴다
 * @param attemptCount 이번 시도를 포함한 시도 수
 * @param leaseToken   이번 점유 토큰. 진행·완료·실패는 이 토큰이 맞을 때만 반영된다
 */
public record SyncJob(UUID id, UUID connectionId, UUID companyId, String sourceSystem, String domainCode,
					  Map<String, Object> scope, Map<String, Object> checkpoint, int attemptCount, int maxAttempts,
					  UUID leaseToken) {

	public SyncJob {
		scope = Map.copyOf(scope);
		checkpoint = Map.copyOf(checkpoint);
	}
}
