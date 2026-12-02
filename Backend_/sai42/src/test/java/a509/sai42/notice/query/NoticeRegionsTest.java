package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 공용 시·도 표로 바꾼 뒤에도 공고 지역 필터 값 검사(422)와 검색 패턴이 예전과 같다.
 */
class NoticeRegionsTest {

	@Test
	void 정식_명칭_17개만_지원하고_옛_이름_줄임말_하위_지역은_지원하지_않는다() {
		assertThat(NoticeRegions.isSupported("서울특별시")).isTrue();
		assertThat(NoticeRegions.isSupported("전북특별자치도")).isTrue();
		assertThat(NoticeRegions.isSupported("전라북도")).isFalse();
		assertThat(NoticeRegions.isSupported("서울")).isFalse();
		assertThat(NoticeRegions.isSupported("경기도 수원시")).isFalse();
		assertThat(NoticeRegions.isSupported(null)).isFalse();
	}

	@Test
	void 검색_패턴은_이름과_이름_공백_퍼센트이고_옛_이름도_함께_찾는다() {
		assertThat(NoticeRegions.likePatterns(List.of("서울특별시", "강원특별자치도"))).containsExactly(
			"서울특별시", "서울특별시 %", "강원특별자치도", "강원특별자치도 %", "강원도", "강원도 %");
		assertThat(NoticeRegions.likePatterns(List.of("전북특별자치도"))).containsExactly(
			"전북특별자치도", "전북특별자치도 %", "전라북도", "전라북도 %");
	}
}
