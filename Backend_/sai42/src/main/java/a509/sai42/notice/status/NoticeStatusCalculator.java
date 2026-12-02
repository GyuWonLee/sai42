package a509.sai42.notice.status;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import a509.sai42.notice.deadline.EffectiveDeadline;

/**
 * 공고 API status 계산 규칙(API 명세 7.1 우선순위 표, 7.2 동일 적용). DB 조회 없이 저장 상태와 유효 마감 시각만 보고 판단한다.
 *
 * <p>유효 마감 시각을 어떤 일정에서 고르는지는 이 클래스 범위가 아니다. 마감 기준 누락·해석 불가·충돌이면 호출자가 empty를 넘긴다.
 */
public final class NoticeStatusCalculator {

	private static final NoticeStatusResult CANCELLED = new NoticeStatusResult(NoticeStatus.CANCELLED, null);
	private static final NoticeStatusResult UNKNOWN =
		new NoticeStatusResult(NoticeStatus.UNKNOWN, NoticeStatusReason.DEADLINE_UNDETERMINED);
	private static final NoticeStatusResult OPEN = new NoticeStatusResult(NoticeStatus.OPEN, null);
	private static final NoticeStatusResult CLOSED = new NoticeStatusResult(NoticeStatus.CLOSED, null);

	private NoticeStatusCalculator() {
	}

	/**
	 * 1. 공식 취소는 마감 정보와 무관하게 CANCELLED. 2. 유효 마감 시각 미확정은 UNKNOWN.
	 * 3·4. 현재 시각이 마감보다 이르면 OPEN, 같거나 이후면 CLOSED. Instant 비교라 timezone이 반영된 같은 시점 기준이다.
	 */
	public static NoticeStatusResult calculate(OpportunityRecordStatus recordStatus, Optional<Instant> effectiveDeadline,
		Instant now) {
		Objects.requireNonNull(recordStatus, "recordStatus");
		Objects.requireNonNull(effectiveDeadline, "effectiveDeadline");
		Objects.requireNonNull(now, "now");
		if (recordStatus == OpportunityRecordStatus.CANCELLED) {
			return CANCELLED;
		}
		return effectiveDeadline
			.map(deadline -> now.isBefore(deadline) ? OPEN : CLOSED)
			.orElse(UNKNOWN);
	}

	/**
	 * EffectiveDeadlineSelector 선택 결과를 그대로 받는다. 미확정 사유와 관계없이 UNKNOWN·DEADLINE_UNDETERMINED다.
	 */
	public static NoticeStatusResult calculate(OpportunityRecordStatus recordStatus, EffectiveDeadline effectiveDeadline,
		Instant now) {
		Objects.requireNonNull(effectiveDeadline, "effectiveDeadline");
		return calculate(recordStatus, effectiveDeadline.effectiveDeadline(), now);
	}
}
