package a509.sai42.integration.procurement.notice.dto;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class ServiceNoticeSearchRequestTest {

	private static final Instant FROM = Instant.parse("2026-10-25T15:00:00Z");
	private static final Instant TO = Instant.parse("2026-10-26T02:14:59Z");

	@Test
	void 정상_요청을_만든다() {
		assertThatCode(() -> new ServiceNoticeSearchRequest(1, 5, FROM, TO)).doesNotThrowAnyException();
		assertThatCode(() -> new ServiceNoticeSearchRequest(1, 5, FROM, FROM)).doesNotThrowAnyException();
	}

	@Test
	void 페이지_번호와_건수는_1_이상이어야_한다() {
		assertThatThrownBy(() -> new ServiceNoticeSearchRequest(0, 5, FROM, TO))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("pageNo");
		assertThatThrownBy(() -> new ServiceNoticeSearchRequest(1, 0, FROM, TO))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("numOfRows");
	}

	@Test
	void 조회_기간은_필수이고_시작이_종료보다_늦을_수_없다() {
		assertThatThrownBy(() -> new ServiceNoticeSearchRequest(1, 5, null, TO))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new ServiceNoticeSearchRequest(1, 5, FROM, null))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new ServiceNoticeSearchRequest(1, 5, TO, FROM))
				.isInstanceOf(IllegalArgumentException.class);
	}
}
