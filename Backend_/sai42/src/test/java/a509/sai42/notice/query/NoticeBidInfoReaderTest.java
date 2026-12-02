package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** 상세 7.2 bidInfo(FE 11-10 요청 8·9번): 목록 항목 원문 값을 그대로 옮기고 게시일만 서울 시각으로 읽는다. */
class NoticeBidInfoReaderTest {

	@Test
	void 원문의_게시일과_계약_낙찰_입찰_방법을_그대로_준다() {
		Map<String, Object> item = new HashMap<>();
		item.put("bidNtceDt", "2026-10-19 10:30:00");
		item.put("cntrctCnclsMthdNm", "제한경쟁");
		item.put("sucsfbidMthdNm", "협상에의한계약-협상에 의한 낙찰자 결정");
		item.put("bidMethdNm", "전자입찰");

		Map<String, Object> info = NoticeBidInfoReader.from(item);

		assertThat(info).containsEntry("available", true)
			.containsEntry("publishedAt", Instant.parse("2026-10-19T01:30:00Z"))
			.containsEntry("publishedAtRaw", "2026-10-19 10:30:00")
			.containsEntry("contractMethodName", "제한경쟁")
			.containsEntry("awardMethodName", "협상에의한계약-협상에 의한 낙찰자 결정")
			.containsEntry("bidMethodName", "전자입찰");
	}

	@Test
	void 빈_값과_없는_필드는_null이고_형식이_다른_게시일은_원문만_남긴다() {
		Map<String, Object> item = new HashMap<>();
		item.put("bidNtceDt", "2026/10/19");
		item.put("cntrctCnclsMthdNm", " ");

		Map<String, Object> info = NoticeBidInfoReader.from(item);

		assertThat(info).containsEntry("available", true).containsEntry("publishedAt", null)
			.containsEntry("publishedAtRaw", "2026/10/19").containsEntry("contractMethodName", null)
			.containsEntry("awardMethodName", null).containsEntry("bidMethodName", null);
		assertThat(NoticeBidInfoReader.seoulInstant("2026-10-19 10:30")).isEqualTo(Instant.parse("2026-10-19T01:30:00Z"));
		assertThat(NoticeBidInfoReader.seoulInstant(null)).isNull();
	}
}
