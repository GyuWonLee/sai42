package a509.sai42.notice.deadline;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 공고 버전의 유효(대표) 마감 시각 선택 규칙. DB 조회 없이 해당 공고 버전·신청 단위의 일정 목록만 보고 판단한다.
 *
 * <p>기능명세 NTC-007·TBD-003, API 3.12·7.1(2026-10-30판): 확인된 필수 마감 후보 중 가장 이른 ends_at을 쓰고,
 * 후보 필수 여부 NULL·마감 누락·해석 불가·해소 불가 충돌이면 미확정(UNKNOWN)이다.
 *
 * <ul>
 *   <li>마감 후보 여부를 먼저 본다. 후보가 아닌 시작·참고 일정은 필수 여부 NULL·해석 실패여도 결과에 영향을 주지 않는다.</li>
 *   <li>후보의 is_required가 NULL이면 제외하지 않고 미확정이다. FALSE 후보는 필수 일정이 아니므로 제외한다.</li>
 *   <li>지난 필수 마감도 후보에 남긴다. 시간이 지났다고 다음 일정으로 넘어가지 않으므로 지나면 CLOSED가 유지된다.</li>
 *   <li>마감 시각은 ends_at이다(ERD 123 ix_opp_deadlines_required_end). starts_at을 마감 시각으로 대체하지 않는다.</li>
 *   <li>필수 후보 하나라도 마감 시각을 쓸 수 없으면 "가장 이른 필수 마감"을 확정할 수 없으므로 미확정이다.
 *       나머지 필수 후보 중 가장 이른 값을 대신 고르지 않는다. 다른 확정 필수 마감이 지났어도 같다(CLOSED 예외 미도입).</li>
 *   <li>같은 동일 업무 키의 필수 후보끼리 ends_at이 다르면 충돌로 미확정이다. 같은 시점이면(시간대 표기만 다름) 충돌이 아니다.
 *       일정 종류가 같다는 이유만으로 충돌로 보지 않는다. 출처 우선순위·정정 근거로 해소한 결과는 호출자가 배제한 뒤 넘긴다.
 *       이 클래스는 출처 우선순위를 정하지 않는다.</li>
 * </ul>
 */
public final class EffectiveDeadlineSelector {

	private EffectiveDeadlineSelector() {
	}

	public static EffectiveDeadline select(Collection<DeadlineSchedule> schedules) {
		Objects.requireNonNull(schedules, "schedules");
		List<DeadlineSchedule> candidates = schedules.stream()
			.map(schedule -> Objects.requireNonNull(schedule, "schedule"))
			.filter(DeadlineSchedule::isCandidate)
			.toList();
		if (candidates.stream().anyMatch(schedule -> schedule.required() == null)) {
			return EffectiveDeadline.undetermined(UndeterminedReason.CANDIDATE_REQUIRED_UNDETERMINED);
		}
		List<DeadlineSchedule> required = candidates.stream()
			.filter(DeadlineSchedule::isConfirmedRequired)
			.toList();
		if (required.isEmpty()) {
			return EffectiveDeadline.undetermined(UndeterminedReason.NO_REQUIRED_SCHEDULE);
		}
		if (required.stream().anyMatch(schedule -> schedule.interpretationStatus() == InterpretationStatus.FAILED)) {
			return EffectiveDeadline.undetermined(UndeterminedReason.REQUIRED_SCHEDULE_INTERPRETATION_FAILED);
		}
		if (required.stream().anyMatch(schedule -> !hasUsableDeadline(schedule))) {
			return EffectiveDeadline.undetermined(UndeterminedReason.REQUIRED_DEADLINE_UNAVAILABLE);
		}
		if (hasSameTaskConflict(required)) {
			return EffectiveDeadline.undetermined(UndeterminedReason.SAME_TASK_DEADLINE_CONFLICT);
		}

		Instant earliest = required.stream()
			.map(DeadlineSchedule::endsAt)
			.min(Instant::compareTo)
			.orElseThrow();
		Set<ScheduleType> types = required.stream()
			.filter(schedule -> schedule.endsAt().equals(earliest))
			.map(DeadlineSchedule::scheduleType)
			.collect(Collectors.toSet());
		return EffectiveDeadline.determined(earliest, types);
	}

	private static boolean hasUsableDeadline(DeadlineSchedule schedule) {
		return schedule.interpretationStatus() == InterpretationStatus.SUCCEEDED && schedule.endsAt() != null;
	}

	private static boolean hasSameTaskConflict(List<DeadlineSchedule> required) {
		Map<String, Set<Instant>> deadlinesByTask = required.stream()
			.filter(schedule -> schedule.sameTaskKey() != null)
			.collect(Collectors.groupingBy(DeadlineSchedule::sameTaskKey,
				Collectors.mapping(DeadlineSchedule::endsAt, Collectors.toSet())));
		return deadlinesByTask.values().stream().anyMatch(deadlines -> deadlines.size() > 1);
	}
}
