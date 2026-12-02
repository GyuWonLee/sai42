package a509.sai42.notice.status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;

import org.junit.jupiter.api.Test;

class NoticeStatusCalculatorTest {

	private static final Instant DEADLINE = Instant.parse("2026-11-05T09:00:00Z");

	@Test
	void 공식_취소는_마감_정보와_무관하게_CANCELLED다() {
		assertThat(calculate(OpportunityRecordStatus.CANCELLED, Optional.of(DEADLINE), DEADLINE.minusSeconds(60)))
			.isEqualTo(new NoticeStatusResult(NoticeStatus.CANCELLED, null));
		assertThat(calculate(OpportunityRecordStatus.CANCELLED, Optional.of(DEADLINE), DEADLINE.plusSeconds(60)))
			.isEqualTo(new NoticeStatusResult(NoticeStatus.CANCELLED, null));
		assertThat(calculate(OpportunityRecordStatus.CANCELLED, Optional.empty(), DEADLINE))
			.isEqualTo(new NoticeStatusResult(NoticeStatus.CANCELLED, null));
	}

	@Test
	void 유효_마감_시각을_확정하지_못하면_UNKNOWN과_DEADLINE_UNDETERMINED다() {
		assertThat(calculate(OpportunityRecordStatus.ACTIVE, Optional.empty(), DEADLINE))
			.isEqualTo(new NoticeStatusResult(NoticeStatus.UNKNOWN, NoticeStatusReason.DEADLINE_UNDETERMINED));
	}

	@Test
	void 마감_전이면_OPEN_같거나_이후면_CLOSED다() {
		assertThat(calculate(OpportunityRecordStatus.ACTIVE, Optional.of(DEADLINE), DEADLINE.minusNanos(1)))
			.isEqualTo(new NoticeStatusResult(NoticeStatus.OPEN, null));
		// 마감 시각과 정확히 같을 때도 CLOSED다(API 7.1 우선순위 4).
		assertThat(calculate(OpportunityRecordStatus.ACTIVE, Optional.of(DEADLINE), DEADLINE))
			.isEqualTo(new NoticeStatusResult(NoticeStatus.CLOSED, null));
		assertThat(calculate(OpportunityRecordStatus.ACTIVE, Optional.of(DEADLINE), DEADLINE.plusSeconds(1)))
			.isEqualTo(new NoticeStatusResult(NoticeStatus.CLOSED, null));
	}

	@Test
	void 다른_timezone으로_표현한_같은_시점은_같은_마감으로_비교한다() {
		Instant seoulDeadline = OffsetDateTime.parse("2026-11-05T18:00:00+09:00").toInstant();

		assertThat(calculate(OpportunityRecordStatus.ACTIVE, Optional.of(seoulDeadline), DEADLINE).status())
			.isEqualTo(NoticeStatus.CLOSED);
		assertThat(calculate(OpportunityRecordStatus.ACTIVE, Optional.of(seoulDeadline), DEADLINE.minusSeconds(1))
			.status()).isEqualTo(NoticeStatus.OPEN);
	}

	@Test
	void 입력이_null이면_거절한다() {
		assertThatThrownBy(() -> calculate(null, Optional.of(DEADLINE), DEADLINE))
			.isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> calculate(OpportunityRecordStatus.ACTIVE, null, DEADLINE))
			.isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> calculate(OpportunityRecordStatus.ACTIVE, Optional.of(DEADLINE), null))
			.isInstanceOf(NullPointerException.class);
	}

	private static NoticeStatusResult calculate(OpportunityRecordStatus recordStatus, Optional<Instant> deadline,
		Instant now) {
		return NoticeStatusCalculator.calculate(recordStatus, deadline, now);
	}
}
