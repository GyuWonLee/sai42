package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.deadline.ScheduleRole;

/** 대표 마감 v1 후보 범위(BE3 11-05 요청: 참고 일정이 필수 여부 미확정 후보와 섞이지 않게 구분). */
class NoticeScheduleRoleTest {

	@Test
	void 입찰_마감만_마감_후보이고_시작_개찰은_참고_일정이다() {
		assertThat(NoticeQueryService.role("schedule/BID_CLOSE")).isEqualTo(ScheduleRole.DEADLINE_CANDIDATE);
		assertThat(NoticeQueryService.role("schedule/BID_BEGIN")).isEqualTo(ScheduleRole.NON_CANDIDATE);
		assertThat(NoticeQueryService.role("schedule/OPENING")).isEqualTo(ScheduleRole.NON_CANDIDATE);
	}

	@Test
	void 원문_링크는_http_s만_돌려준다() {
		assertThat(NoticeQueryService.originalUrl(" https://www.g2b.go.kr/x ")).isEqualTo("https://www.g2b.go.kr/x");
		assertThat(NoticeQueryService.originalUrl("javascript:alert(1)")).isNull();
		assertThat(NoticeQueryService.originalUrl(null)).isNull();
	}
}
