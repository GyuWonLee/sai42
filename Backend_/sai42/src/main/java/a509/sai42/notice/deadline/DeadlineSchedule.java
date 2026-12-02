package a509.sai42.notice.deadline;

import java.time.Instant;
import java.util.Objects;

/**
 * 마감 선택에 쓰는 공고 버전 일정 1건(ERD 123 opportunity_deadlines 중 필요한 값과 호출자가 정한 후보 여부·동일 업무 키).
 *
 * @param role        대표 마감 후보 여부. ERD 123 컬럼이 아니라 호출자가 후보 범위 정책으로 정한다
 * @param sameTaskKey 동일 업무 일정 식별 키(API 3.12). 같은 키의 일정은 같은 업무로 본다. 식별하지 않았으면 null이며 다른 일정과 묶지 않는다.
 *                    source_schedule_key(원천 관측 ID)와 다르다
 * @param endsAt      ends_at. 없으면 null
 * @param required    is_required. 필수 판단 정책을 적용하지 않았으면 null
 */
public record DeadlineSchedule(ScheduleType scheduleType, ScheduleRole role, String sameTaskKey, Instant endsAt,
							   Boolean required, InterpretationStatus interpretationStatus) {

	public DeadlineSchedule {
		Objects.requireNonNull(scheduleType, "scheduleType");
		Objects.requireNonNull(role, "role");
		Objects.requireNonNull(interpretationStatus, "interpretationStatus");
		if (sameTaskKey != null && sameTaskKey.isBlank()) {
			throw new IllegalArgumentException("sameTaskKey는 null이거나 공백이 아닌 값이어야 한다");
		}
	}

	boolean isCandidate() {
		return role == ScheduleRole.DEADLINE_CANDIDATE;
	}

	boolean isConfirmedRequired() {
		return Boolean.TRUE.equals(required);
	}
}
