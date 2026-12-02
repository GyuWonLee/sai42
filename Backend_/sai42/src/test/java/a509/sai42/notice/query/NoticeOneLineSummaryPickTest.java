package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.query.NoticeViews.OneLineSummary;

/** OVERVIEW를 채택한 R이 여럿일 때 한 줄 요약 고르기와 응답용 문장 고치기(162 독립 검토, BE3 11-11 회신 반영). */
class NoticeOneLineSummaryPickTest {

	private static final UUID REVISION = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

	private static OneLineSummary s(String id, String text) {
		return new OneLineSummary(UUID.fromString("00000000-0000-0000-0000-0000000000" + id), REVISION, text);
	}

	@Test
	void 서로_다른_R의_문장이_같으면_가장_작은_id로_준다() {
		assertThat(NoticeOneLineSummaryReader.pick(List.of(s("02", "같은 문장"), s("01", "같은 문장"))))
			.isEqualTo(s("01", "같은 문장"));
		// 고친 값이 같으면 같은 문장으로 본다
		assertThat(NoticeOneLineSummaryReader.pick(List.of(s("02", "같은\n문장"), s("01", "같은 문장"))))
			.isEqualTo(s("01", "같은 문장"));
	}

	@Test
	void 줄바꿈과_연속_공백은_응답에서만_공백_하나로_줄이고_앞뒤를_자른다() {
		assertThat(NoticeOneLineSummaryReader.pick(List.of(s("01", " 첫 줄\r\n둘째   줄 셋째 "))))
			.isEqualTo(s("01", "첫 줄 둘째 줄 셋째"));
		// 줄바꿈 때문에 101자였던 것은 고친 뒤 100자라 준다
		assertThat(NoticeOneLineSummaryReader.pick(List.of(s("01", "가".repeat(50) + "\n" + "나".repeat(49)))).text())
			.isEqualTo("가".repeat(50) + " " + "나".repeat(49));
	}

	@Test
	void 문장이_서로_다르거나_후보가_없거나_고친_뒤_비거나_100자를_넘으면_주지_않는다() {
		assertThat(NoticeOneLineSummaryReader.pick(List.of(s("01", "가"), s("02", "나")))).isNull();
		assertThat(NoticeOneLineSummaryReader.pick(List.of())).isNull();
		assertThat(NoticeOneLineSummaryReader.pick(List.of(s("01", " \n ")))).isNull();
		assertThat(NoticeOneLineSummaryReader.pick(List.of(s("01", "가".repeat(101))))).isNull();
		assertThat(NoticeOneLineSummaryReader.pick(List.of(s("01", "한 줄")))).isEqualTo(s("01", "한 줄"));
	}
}
