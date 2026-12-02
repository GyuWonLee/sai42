package a509.sai42.notice.review;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.time.Clock;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.notice.quality.QualityTransitionService;

class NoticeReviewServiceDisabledTest {

	@Test
	void 기본_설정_비활성이면_권한_확인_전에_503으로_거절하고_아무것도_쓰지_않는다() {
		MembershipQueryService memberships = mock(MembershipQueryService.class);
		NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
		QualityTransitionService transitions = mock(QualityTransitionService.class);
		NoticeReviewService service = new NoticeReviewService(false, memberships, jdbc, transitions,
			mock(NoticeAdoptionReader.class), Clock.systemUTC());

		assertThatThrownBy(() -> service.review(UUID.randomUUID(), UUID.randomUUID(),
			new NoticeReviewService.Request(NoticeReviewService.Decision.APPROVED, 1L, UUID.randomUUID(), 1L, "x")))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> org.assertj.core.api.Assertions.assertThat(e.getErrorCode())
					.isEqualTo(CommonErrorCode.TEMPORARILY_UNAVAILABLE));
		verifyNoInteractions(memberships, jdbc, transitions);
	}
}
