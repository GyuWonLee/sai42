package a509.sai42.notice.fixedinput;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;
import a509.sai42.notice.fixedinput.NoticeBidDeadlines.Deadlines;
import tools.jackson.databind.json.JsonMapper;

/** 고정 입력 날짜 4칸 변환(BE3 11-11 NoticeDates). DB 없이 기준일 읽기만 흉내 낸다. */
class NoticeFixedInputPortDatesTest {

	private static final Instant FIRST = Instant.parse("2026-10-27T10:34:00Z");
	private static final Instant CORRECTED = Instant.parse("2026-11-09T06:47:00Z");
	private static final Instant REG = Instant.parse("2026-11-16T09:00:00Z");
	private static final Instant CLOSE = Instant.parse("2026-11-17T01:00:00Z");

	private NoticeDates dates(Deadlines read) {
		NoticeBidDeadlines deadlines = mock(NoticeBidDeadlines.class);
		UUID version = UUID.randomUUID();
		when(deadlines.read(version)).thenReturn(Optional.ofNullable(read));
		return new NoticeFixedInputPortAdapter(null, null, null, deadlines, JsonMapper.builder().build()).dates(version);
	}

	@Test
	void 기준일을_그대로_네_칸에_넣는다() {
		assertThat(dates(new Deadlines(CLOSE, REG, CORRECTED, FIRST))).isEqualTo(new NoticeDates(CORRECTED, FIRST, REG, CLOSE));
	}

	@Test
	void 최초_게시일이_이_차수_게시일보다_늦은_어긋난_원천은_최초_게시일만_null로_넘긴다() {
		// 포트 불변식(최초 ≤ 이 차수) 위반으로 고정 입력 전체가 실패하지 않게
		assertThat(dates(new Deadlines(CLOSE, REG, FIRST, CORRECTED))).isEqualTo(new NoticeDates(FIRST, null, REG, CLOSE));
	}

	@Test
	void 버전이_없거나_날짜_칸_없이_만든_어댑터는_모두_null이다() {
		assertThat(dates(null)).isEqualTo(NoticeDates.UNKNOWN);
		assertThat(new NoticeFixedInputPortAdapter(null, null, null).dates(UUID.randomUUID())).isEqualTo(NoticeDates.UNKNOWN);
	}

	@Test
	void 비교_칸은_객체일_때만_원문으로_넘긴다() {
		var adapter = new NoticeFixedInputPortAdapter(null, null, null);
		assertThat(adapter.comparison("{\"ruleType\":\"X\",\"comparison\":{\"operator\":\"GTE\"}}").path("operator").asString())
			.isEqualTo("GTE");
		assertThat(adapter.comparison("{\"ruleType\":\"X\"}")).isNull();
		assertThat(adapter.comparison("{\"comparison\":\"GTE\"}")).isNull();
		assertThat(adapter.comparison(null)).isNull();
	}
}
