package a509.sai42.notice.deadline;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * 유효 마감 선택 결과. 확정이면 deadline과 그 시각의 일정 종류, 미확정이면 사유만 있다.
 *
 * <p>같은 시각에 필수 일정이 여러 종류면 하나를 임의로 고르지 않고 모두 담는다. 화면 표시 종류 선택은 정해지지 않았다.
 */
public record EffectiveDeadline(Instant deadline, Set<ScheduleType> scheduleTypes, UndeterminedReason undeterminedReason) {

	static EffectiveDeadline determined(Instant deadline, Set<ScheduleType> scheduleTypes) {
		return new EffectiveDeadline(deadline, Set.copyOf(scheduleTypes), null);
	}

	static EffectiveDeadline undetermined(UndeterminedReason reason) {
		return new EffectiveDeadline(null, Set.of(), reason);
	}

	public boolean isDetermined() {
		return deadline != null;
	}

	/**
	 * NoticeStatusCalculator에 넘기는 값. 미확정이면 empty.
	 */
	public Optional<Instant> effectiveDeadline() {
		return Optional.ofNullable(deadline);
	}
}
