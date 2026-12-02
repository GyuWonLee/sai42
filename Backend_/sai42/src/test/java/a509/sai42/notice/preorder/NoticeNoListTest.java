package a509.sai42.notice.preorder;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class NoticeNoListTest {

	@Test
	void 빈_값은_칸이_없다() {
		assertThat(NoticeNoList.parse(null)).isEmpty();
		assertThat(NoticeNoList.parse("  ")).isEmpty();
	}

	@Test
	void 쉼표_공백으로_나누고_차수_꼬리를_떼며_모양이_다르면_해석_실패로_둔다() {
		List<NoticeNoList.Entry> entries = NoticeNoList.parse("R26BK01234567-000, r26bk07654321 ; 사업-1");

		assertThat(entries).extracting(NoticeNoList.Entry::index).containsExactly(0, 1, 2);
		assertThat(entries).extracting(NoticeNoList.Entry::noticeNo)
			.containsExactly("R26BK01234567", "R26BK07654321", null);
		assertThat(entries.get(2).token()).isEqualTo("사업-1");
		assertThat(entries.get(2).parsed()).isFalse();
	}

	@Test
	void 실호출_형식_발주계획은_차수_3자리를_붙여_주고_사전규격은_공고번호만_준다() {
		List<NoticeNoList.Entry> plan = NoticeNoList.parse("R26BK01813378000,R26BK01813379001");
		assertThat(plan).extracting(NoticeNoList.Entry::noticeNo).containsExactly("R26BK01813378", "R26BK01813379");
		assertThat(plan).extracting(NoticeNoList.Entry::noticeOrder).containsExactly("000", "001");

		List<NoticeNoList.Entry> spec = NoticeNoList.parse("R26BK01777939,R26BK01759892");
		assertThat(spec).extracting(NoticeNoList.Entry::noticeNo).containsExactly("R26BK01777939", "R26BK01759892");
		assertThat(spec).extracting(NoticeNoList.Entry::noticeOrder).containsOnlyNulls();
		// 모양이 다른 번호는 추정하지 않는다
		assertThat(NoticeNoList.parse("20261234567").getFirst().parsed()).isFalse();
	}

	@Test
	void 조달_방식은_원천_두_값만_대응하고_나머지는_UNKNOWN() {
		assertThat(PreOrderWriter.procurementMethod("중앙조달")).isEqualTo("CENTRAL");
		assertThat(PreOrderWriter.procurementMethod("자체조달")).isEqualTo("SELF");
		assertThat(PreOrderWriter.procurementMethod("기타")).isEqualTo("UNKNOWN");
		assertThat(PreOrderWriter.procurementMethod(null)).isEqualTo("UNKNOWN");
	}
}
