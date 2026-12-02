package a509.sai42.user.notification.delivery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import a509.sai42.recommendation.dto.response.RecommendationCardResponse;

class NotificationComposerLinkTest {
	@Test
	void digest_link_opens_the_parent_announcement_not_the_application_unit() {
		var card = mock(RecommendationCardResponse.class);
		UUID unit = UUID.randomUUID(), parent = UUID.randomUUID();
		when(card.noticeId()).thenReturn(unit);
		when(card.parentNoticeId()).thenReturn(parent);
		assertEquals(parent, NotificationComposer.detailNoticeId(card));
	}

	@Test
	void digest_link_falls_back_to_notice_id_without_a_parent() {
		var card = mock(RecommendationCardResponse.class);
		UUID unit = UUID.randomUUID();
		when(card.noticeId()).thenReturn(unit);
		assertEquals(unit, NotificationComposer.detailNoticeId(card));
	}
}
