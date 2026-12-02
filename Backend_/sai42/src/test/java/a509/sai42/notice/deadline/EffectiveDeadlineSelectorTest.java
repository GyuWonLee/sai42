package a509.sai42.notice.deadline;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.status.NoticeStatus;
import a509.sai42.notice.status.NoticeStatusCalculator;
import a509.sai42.notice.status.NoticeStatusReason;
import a509.sai42.notice.status.NoticeStatusResult;
import a509.sai42.notice.status.OpportunityRecordStatus;

class EffectiveDeadlineSelectorTest {

	private static final Instant BRIEFING_AT = Instant.parse("2026-11-01T01:00:00Z");
	private static final Instant REGISTRATION_END = Instant.parse("2026-11-04T09:00:00Z");
	private static final Instant SUBMISSION_END = Instant.parse("2026-11-05T09:00:00Z");

	@Test
	void 확인된_필수_후보_중_가장_먼저_도래하는_마감을_고른다() {
		EffectiveDeadline selected = select(
			required(ScheduleType.APPLICATION, SUBMISSION_END),
			required(ScheduleType.REGISTRATION, REGISTRATION_END));

		assertThat(selected.isDetermined()).isTrue();
		assertThat(selected.deadline()).isEqualTo(REGISTRATION_END);
		assertThat(selected.scheduleTypes()).containsExactly(ScheduleType.REGISTRATION);
		assertThat(selected.undeterminedReason()).isNull();
	}

	@Test
	void 필수가_아닌_후보는_더_이르더라도_고르지_않는다() {
		EffectiveDeadline selected = select(
			candidate(ScheduleType.BRIEFING, BRIEFING_AT, false, InterpretationStatus.SUCCEEDED),
			required(ScheduleType.APPLICATION, SUBMISSION_END));

		assertThat(selected.deadline()).isEqualTo(SUBMISSION_END);
		assertThat(selected.scheduleTypes()).containsExactly(ScheduleType.APPLICATION);
	}

	@Test
	void 마감_후보의_필수_여부가_NULL이면_제외하지_않고_미확정이다() {
		// API 3.12·7.1: 후보의 is_required=NULL은 임의 제외하지 않고 UNKNOWN이다.
		EffectiveDeadline selected = select(
			candidate(ScheduleType.OTHER, BRIEFING_AT, null, InterpretationStatus.SUCCEEDED),
			required(ScheduleType.APPLICATION, SUBMISSION_END));

		assertUndetermined(selected, UndeterminedReason.CANDIDATE_REQUIRED_UNDETERMINED);
		assertThat(NoticeStatusCalculator.calculate(OpportunityRecordStatus.ACTIVE, selected, BRIEFING_AT))
			.isEqualTo(new NoticeStatusResult(NoticeStatus.UNKNOWN, NoticeStatusReason.DEADLINE_UNDETERMINED));
	}

	@Test
	void 마감_후보의_필수_여부_NULL은_해석_상태와_관계없이_미확정이다() {
		assertUndetermined(select(
				required(ScheduleType.APPLICATION, SUBMISSION_END),
				candidate(ScheduleType.REGISTRATION, null, null, InterpretationStatus.NOT_COLLECTED)),
			UndeterminedReason.CANDIDATE_REQUIRED_UNDETERMINED);
		// 확정 필수 후보가 하나도 없어도 NULL 후보가 있으면 "마감 기준 누락"이 아니라 필수 여부 미확정이다.
		assertUndetermined(select(
				candidate(ScheduleType.APPLICATION, SUBMISSION_END, null, InterpretationStatus.SUCCEEDED)),
			UndeterminedReason.CANDIDATE_REQUIRED_UNDETERMINED);
	}

	@Test
	void 확정_필수_마감이_지났어도_다른_후보의_필수_여부가_NULL이면_CLOSED가_아니라_미확정이다() {
		// API 3.12: "확정 필수 마감 하나가 지났으면 미확정 후보와 무관하게 CLOSED" 예외는 도입하지 않는다.
		EffectiveDeadline selected = select(
			required(ScheduleType.REGISTRATION, REGISTRATION_END),
			candidate(ScheduleType.APPLICATION, SUBMISSION_END, null, InterpretationStatus.SUCCEEDED));

		assertThat(NoticeStatusCalculator.calculate(OpportunityRecordStatus.ACTIVE, selected,
			REGISTRATION_END.plusSeconds(3600)).status()).isEqualTo(NoticeStatus.UNKNOWN);
	}

	@Test
	void 시작_일정과_참고_일정의_필수_여부_NULL은_대표_마감에_영향을_주지_않는다() {
		EffectiveDeadline selected = select(
			// 시작 일정: 시작 시각만 해석돼 ends_at이 없다.
			nonCandidate(ScheduleType.PRESENTATION, null, null, InterpretationStatus.SUCCEEDED),
			// 참고 일정: 마감보다 이른 설명회.
			nonCandidate(ScheduleType.BRIEFING, BRIEFING_AT, null, InterpretationStatus.SUCCEEDED),
			required(ScheduleType.APPLICATION, SUBMISSION_END));

		assertThat(selected.isDetermined()).isTrue();
		assertThat(selected.deadline()).isEqualTo(SUBMISSION_END);
		assertThat(selected.scheduleTypes()).containsExactly(ScheduleType.APPLICATION);
	}

	@Test
	void 후보가_아닌_일정은_필수로_표시돼_있고_더_이르더라도_대표_마감이_되지_않는다() {
		EffectiveDeadline selected = select(
			nonCandidate(ScheduleType.BRIEFING, BRIEFING_AT, true, InterpretationStatus.SUCCEEDED),
			nonCandidate(ScheduleType.OTHER, null, true, InterpretationStatus.FAILED),
			required(ScheduleType.APPLICATION, SUBMISSION_END));

		assertThat(selected.deadline()).isEqualTo(SUBMISSION_END);
	}

	@Test
	void 필수_마감이_지나면_이후_필수_후보가_남아_있어도_CLOSED를_유지한다() {
		EffectiveDeadline selected = select(
			required(ScheduleType.REGISTRATION, REGISTRATION_END),
			required(ScheduleType.APPLICATION, SUBMISSION_END));
		Instant betweenDeadlines = REGISTRATION_END.plusSeconds(3600);

		// 지난 등록 마감을 버리고 다음 일정(제출 마감)으로 넘어가 OPEN이 되지 않는다.
		assertThat(selected.deadline()).isEqualTo(REGISTRATION_END);
		assertThat(NoticeStatusCalculator.calculate(OpportunityRecordStatus.ACTIVE, selected, betweenDeadlines)
			.status()).isEqualTo(NoticeStatus.CLOSED);
		assertThat(NoticeStatusCalculator.calculate(OpportunityRecordStatus.ACTIVE, selected, SUBMISSION_END.plusSeconds(1))
			.status()).isEqualTo(NoticeStatus.CLOSED);
	}

	@Test
	void 필수_후보가_없으면_마감_기준_누락으로_미확정이다() {
		assertUndetermined(select(), UndeterminedReason.NO_REQUIRED_SCHEDULE);
		assertUndetermined(select(
				candidate(ScheduleType.BRIEFING, BRIEFING_AT, false, InterpretationStatus.SUCCEEDED),
				nonCandidate(ScheduleType.APPLICATION, SUBMISSION_END, true, InterpretationStatus.SUCCEEDED)),
			UndeterminedReason.NO_REQUIRED_SCHEDULE);
		// 후보가 아닌 일정만 있고 그 필수 여부가 NULL이어도 필수 여부 미확정이 아니라 마감 기준 누락이다.
		assertUndetermined(select(
				nonCandidate(ScheduleType.BRIEFING, BRIEFING_AT, null, InterpretationStatus.SUCCEEDED)),
			UndeterminedReason.NO_REQUIRED_SCHEDULE);
	}

	@Test
	void 필수_후보_하나라도_해석에_실패하면_다른_필수_마감으로_대신하지_않는다() {
		assertUndetermined(select(
				required(ScheduleType.APPLICATION, SUBMISSION_END),
				candidate(ScheduleType.REGISTRATION, null, true, InterpretationStatus.FAILED)),
			UndeterminedReason.REQUIRED_SCHEDULE_INTERPRETATION_FAILED);
	}

	@Test
	void 필수_후보의_마감_시각을_쓸_수_없으면_미확정이다() {
		// 미수집
		assertUndetermined(select(
				required(ScheduleType.APPLICATION, SUBMISSION_END),
				candidate(ScheduleType.REGISTRATION, null, true, InterpretationStatus.NOT_COLLECTED)),
			UndeterminedReason.REQUIRED_DEADLINE_UNAVAILABLE);
		// 필수인데 비적용으로 해석됨
		assertUndetermined(select(
				required(ScheduleType.APPLICATION, SUBMISSION_END),
				candidate(ScheduleType.REGISTRATION, null, true, InterpretationStatus.NOT_APPLICABLE)),
			UndeterminedReason.REQUIRED_DEADLINE_UNAVAILABLE);
		// 해석은 성공했지만 starts_at만 있고 ends_at이 없음. 선택 입력에 starts_at을 받지 않으므로 대체될 수 없다.
		assertUndetermined(select(
				required(ScheduleType.APPLICATION, SUBMISSION_END),
				candidate(ScheduleType.PRESENTATION, null, true, InterpretationStatus.SUCCEEDED)),
			UndeterminedReason.REQUIRED_DEADLINE_UNAVAILABLE);
	}

	@Test
	void 필수가_아닌_후보의_해석_실패는_선택에_영향을_주지_않는다() {
		EffectiveDeadline selected = select(
			candidate(ScheduleType.BRIEFING, null, false, InterpretationStatus.FAILED),
			required(ScheduleType.APPLICATION, SUBMISSION_END));

		assertThat(selected.deadline()).isEqualTo(SUBMISSION_END);
	}

	@Test
	void 동일_업무_필수_후보의_마감_시각이_다르면_충돌로_미확정이다() {
		EffectiveDeadline selected = select(
			sameTask("submission-round-1", ScheduleType.APPLICATION, SUBMISSION_END),
			sameTask("submission-round-1", ScheduleType.APPLICATION, SUBMISSION_END.plusSeconds(86400)),
			required(ScheduleType.REGISTRATION, REGISTRATION_END));

		// 충돌한 업무보다 이른 다른 필수 마감이 있어도 그 값으로 대신하지 않는다.
		assertUndetermined(selected, UndeterminedReason.SAME_TASK_DEADLINE_CONFLICT);
	}

	@Test
	void 동일_업무의_같은_시점을_다른_시간대로_표기한_것은_충돌이_아니다() {
		Instant kst = OffsetDateTime.parse("2026-11-05T18:00:00+09:00").toInstant();
		EffectiveDeadline selected = select(
			sameTask("submission-round-1", ScheduleType.APPLICATION, kst),
			sameTask("submission-round-1", ScheduleType.APPLICATION, SUBMISSION_END));

		assertThat(selected.deadline()).isEqualTo(SUBMISSION_END);
		assertThat(selected.scheduleTypes()).containsExactly(ScheduleType.APPLICATION);
	}

	@Test
	void 같은_종류라도_다른_업무의_서로_다른_마감은_충돌이_아니다() {
		EffectiveDeadline selected = select(
			sameTask("submission-round-1", ScheduleType.APPLICATION, REGISTRATION_END),
			sameTask("submission-round-2", ScheduleType.APPLICATION, SUBMISSION_END),
			// 동일 업무 키가 없으면 다른 일정과 같은 업무로 묶지 않는다.
			required(ScheduleType.APPLICATION, SUBMISSION_END.plusSeconds(86400)));

		assertThat(selected.deadline()).isEqualTo(REGISTRATION_END);
		assertThat(selected.scheduleTypes()).containsExactly(ScheduleType.APPLICATION);
	}

	@Test
	void 동일_업무_키가_같아도_후보가_아니거나_필수가_아닌_일정은_충돌_검사에_쓰지_않는다() {
		EffectiveDeadline selected = select(
			sameTask("submission-round-1", ScheduleType.APPLICATION, SUBMISSION_END),
			new DeadlineSchedule(ScheduleType.APPLICATION, ScheduleRole.NON_CANDIDATE, "submission-round-1",
				BRIEFING_AT, true, InterpretationStatus.SUCCEEDED),
			new DeadlineSchedule(ScheduleType.APPLICATION, ScheduleRole.DEADLINE_CANDIDATE, "submission-round-1",
				REGISTRATION_END, false, InterpretationStatus.SUCCEEDED));

		assertThat(selected.deadline()).isEqualTo(SUBMISSION_END);
	}

	@Test
	void 같은_시각의_필수_후보가_여러_종류면_종류를_하나만_고르지_않고_모두_돌려준다() {
		EffectiveDeadline selected = select(
			required(ScheduleType.APPLICATION, SUBMISSION_END),
			required(ScheduleType.DOCUMENT_SUBMISSION, SUBMISSION_END));

		assertThat(selected.deadline()).isEqualTo(SUBMISSION_END);
		assertThat(selected.scheduleTypes())
			.isEqualTo(Set.of(ScheduleType.APPLICATION, ScheduleType.DOCUMENT_SUBMISSION));
	}

	@Test
	void 선택_결과를_NoticeStatusCalculator에_그대로_넘긴다() {
		EffectiveDeadline selected = select(
			required(ScheduleType.APPLICATION, SUBMISSION_END),
			required(ScheduleType.REGISTRATION, REGISTRATION_END));

		assertThat(NoticeStatusCalculator.calculate(OpportunityRecordStatus.ACTIVE, selected,
			REGISTRATION_END.minusSeconds(1)).status()).isEqualTo(NoticeStatus.OPEN);
		// 가장 먼저 도래하는 필수 마감(등록 마감) 시각부터 CLOSED다.
		assertThat(NoticeStatusCalculator.calculate(OpportunityRecordStatus.ACTIVE, selected, REGISTRATION_END)
			.status()).isEqualTo(NoticeStatus.CLOSED);
		assertThat(NoticeStatusCalculator.calculate(OpportunityRecordStatus.CANCELLED, selected,
			REGISTRATION_END.minusSeconds(1)).status()).isEqualTo(NoticeStatus.CANCELLED);

		EffectiveDeadline undetermined = select();
		assertThat(NoticeStatusCalculator.calculate(OpportunityRecordStatus.ACTIVE, undetermined, SUBMISSION_END))
			.isEqualTo(new NoticeStatusResult(NoticeStatus.UNKNOWN, NoticeStatusReason.DEADLINE_UNDETERMINED));
		// 미확정이어도 공식 취소가 우선이다.
		EffectiveDeadline nullCandidate = select(
			candidate(ScheduleType.APPLICATION, SUBMISSION_END, null, InterpretationStatus.SUCCEEDED));
		assertThat(NoticeStatusCalculator.calculate(OpportunityRecordStatus.CANCELLED, nullCandidate, SUBMISSION_END)
			.status()).isEqualTo(NoticeStatus.CANCELLED);
	}

	@Test
	void 입력이_null이거나_동일_업무_키가_공백이면_거절한다() {
		assertThatThrownBy(() -> EffectiveDeadlineSelector.select(null)).isInstanceOf(NullPointerException.class);
		List<DeadlineSchedule> withNull = new ArrayList<>();
		withNull.add(null);
		assertThatThrownBy(() -> EffectiveDeadlineSelector.select(withNull)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> new DeadlineSchedule(null, ScheduleRole.DEADLINE_CANDIDATE, null, SUBMISSION_END, true,
			InterpretationStatus.SUCCEEDED)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> new DeadlineSchedule(ScheduleType.APPLICATION, null, null, SUBMISSION_END, true,
			InterpretationStatus.SUCCEEDED)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> new DeadlineSchedule(ScheduleType.APPLICATION, ScheduleRole.DEADLINE_CANDIDATE, " ",
			SUBMISSION_END, true, InterpretationStatus.SUCCEEDED)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> NoticeStatusCalculator.calculate(OpportunityRecordStatus.ACTIVE,
			(EffectiveDeadline)null, SUBMISSION_END)).isInstanceOf(NullPointerException.class);
	}

	private static EffectiveDeadline select(DeadlineSchedule... schedules) {
		return EffectiveDeadlineSelector.select(Arrays.asList(schedules));
	}

	private static DeadlineSchedule required(ScheduleType type, Instant endsAt) {
		return candidate(type, endsAt, true, InterpretationStatus.SUCCEEDED);
	}

	private static DeadlineSchedule sameTask(String sameTaskKey, ScheduleType type, Instant endsAt) {
		return new DeadlineSchedule(type, ScheduleRole.DEADLINE_CANDIDATE, sameTaskKey, endsAt, true,
			InterpretationStatus.SUCCEEDED);
	}

	private static DeadlineSchedule candidate(ScheduleType type, Instant endsAt, Boolean required,
		InterpretationStatus status) {
		return new DeadlineSchedule(type, ScheduleRole.DEADLINE_CANDIDATE, null, endsAt, required, status);
	}

	private static DeadlineSchedule nonCandidate(ScheduleType type, Instant endsAt, Boolean required,
		InterpretationStatus status) {
		return new DeadlineSchedule(type, ScheduleRole.NON_CANDIDATE, null, endsAt, required, status);
	}

	private static void assertUndetermined(EffectiveDeadline selected, UndeterminedReason reason) {
		assertThat(selected.isDetermined()).isFalse();
		assertThat(selected.effectiveDeadline()).isEmpty();
		assertThat(selected.scheduleTypes()).isEmpty();
		assertThat(selected.undeterminedReason()).isEqualTo(reason);
	}
}
