package a509.sai42.notice.collection;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 작업자가 가져간 공고 수집 작업(ERD 047, job_type NOTICE) 한 건.
 *
 * @param scope          수집 범위(scope_json). 등록 후 바뀌지 않는다
 * @param criteria       완료 기준(completion_criteria_json). 등록 후 바뀌지 않는다
 * @param checkpoint     진행 위치(checkpoint_json, schema_version 제외). 전진은 {@code NoticeSyncJobService.commitPage}가 하고
 *                       실행기는 {@link #withCheckpoint}로 전진한 값을 든다. ERD 5.2.2 구조라 null 값(last_committed_api_call_id 등)이 있다
 * @param attemptCount   이번 시도를 포함한 시도 수
 * @param leaseToken     이번 점유 토큰. 갱신·실패 기록은 이 토큰이 맞을 때만 반영된다
 * @param leaseExpiresAt 점유 만료 시각
 */
public record NoticeSyncJob(UUID id, String sourceSystem, String domainCode, Map<String, Object> scope,
							NoticeCollectionCriteria criteria, Map<String, Object> checkpoint, int attemptCount,
							int maxAttempts, UUID leaseToken, Instant leaseExpiresAt) {

	public NoticeSyncJob {
		scope = Map.copyOf(scope);
		checkpoint = Collections.unmodifiableMap(new LinkedHashMap<>(checkpoint));
	}

	/** 전진한 진행 위치를 든 같은 작업. */
	public NoticeSyncJob withCheckpoint(Map<String, Object> next) {
		return new NoticeSyncJob(id, sourceSystem, domainCode, scope, criteria, next, attemptCount, maxAttempts,
			leaseToken, leaseExpiresAt);
	}

	/**
	 * 진행 위치의 다음 페이지 번호(position.mode = PAGE). 다른 방식이면 예외다.
	 */
	public int nextPageNo() {
		if (!(checkpoint.get("position") instanceof Map<?, ?> position) || !"PAGE".equals(position.get("mode"))
			|| !(position.get("next_page_no") instanceof Number pageNo)) {
			throw new IllegalStateException("PAGE 방식 진행 위치가 아닙니다: " + id);
		}
		return pageNo.intValue();
	}
}
