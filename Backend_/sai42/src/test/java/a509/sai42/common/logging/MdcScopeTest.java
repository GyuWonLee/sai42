package a509.sai42.common.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

class MdcScopeTest {

	@AfterEach
	void tearDown() {
		MDC.clear();
	}

	@Test
	void 범위가_끝나면_작업_ID를_지운다() {
		try (MdcScope scope = MdcScope.with(MdcKeys.EVENT_ID, "event-1").and(MdcKeys.DISPATCH_REQUEST_ID, "event-1")) {
			assertThat(MDC.get(MdcKeys.EVENT_ID)).isEqualTo("event-1");
			assertThat(MDC.get(MdcKeys.DISPATCH_REQUEST_ID)).isEqualTo("event-1");
		}

		assertThat(MDC.get(MdcKeys.EVENT_ID)).isNull();
		assertThat(MDC.get(MdcKeys.DISPATCH_REQUEST_ID)).isNull();
	}

	@Test
	void 범위가_끝나면_이전_값을_되돌린다() {
		MDC.put(MdcKeys.REQUEST_ID, "req_outer");

		try (MdcScope scope = MdcScope.with(MdcKeys.REQUEST_ID, "req_inner").and(MdcKeys.JOB_ID, "job-1")) {
			assertThat(MDC.get(MdcKeys.REQUEST_ID)).isEqualTo("req_inner");
		}

		assertThat(MDC.get(MdcKeys.REQUEST_ID)).isEqualTo("req_outer");
		assertThat(MDC.get(MdcKeys.JOB_ID)).isNull();
	}
}
