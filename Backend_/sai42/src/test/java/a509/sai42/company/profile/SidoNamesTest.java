package a509.sai42.company.profile;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * `company` 저장용 시·도 이름 정규화. 정식·옛 이름은 공용 표를, 줄임말은 `company` 표를 쓴다.
 */
class SidoNamesTest {

	@Test
	void 정식_명칭_옛_이름_줄임말을_정식_명칭으로_바꾼다() {
		assertThat(SidoNames.normalize("서울특별시")).contains("서울특별시");
		assertThat(SidoNames.normalize("강원도")).contains("강원특별자치도");
		assertThat(SidoNames.normalize("전라북도")).contains("전북특별자치도");
		assertThat(SidoNames.normalize(" 서울 ")).contains("서울특별시");
		assertThat(SidoNames.normalize("서울시")).contains("서울특별시");
		assertThat(SidoNames.normalize("경기")).contains("경기도");
		assertThat(SidoNames.normalize("전북")).contains("전북특별자치도");
		assertThat(SidoNames.normalize("세종시")).contains("세종특별자치시");
		assertThat(SidoNames.normalize("제주도")).contains("제주특별자치도");
	}

	@Test
	void 모르는_이름_겹치는_광주시_빈_값은_바꾸지_않는다() {
		// 경기도 광주시와 겹친다
		assertThat(SidoNames.normalize("광주시")).isEmpty();
		assertThat(SidoNames.normalize("광주")).isEmpty();
		assertThat(SidoNames.normalize("광주광역시")).contains("광주광역시");
		assertThat(SidoNames.normalize("해운대")).isEmpty();
		// 한 단어만 받는다(하위 지역이 붙은 원문은 fromAddress로)
		assertThat(SidoNames.normalize("경기도 수원시")).isEmpty();
		assertThat(SidoNames.normalize(" ")).isEmpty();
		assertThat(SidoNames.normalize(null)).isEmpty();
	}

	@Test
	void 시도_코드는_정식_명칭으로_바꾸고_강원_전북은_옛_코드도_받는다() {
		assertThat(SidoNames.fromCode("11")).contains("서울특별시");
		assertThat(SidoNames.fromCode("29")).contains("광주광역시");
		assertThat(SidoNames.fromCode("41")).contains("경기도");
		assertThat(SidoNames.fromCode("42")).contains("강원특별자치도");
		assertThat(SidoNames.fromCode("51")).contains("강원특별자치도");
		assertThat(SidoNames.fromCode("45")).contains("전북특별자치도");
		assertThat(SidoNames.fromCode("52")).contains("전북특별자치도");
		assertThat(SidoNames.fromCode("99")).isEmpty();
		assertThat(SidoNames.fromCode(null)).isEmpty();
	}

	@Test
	void 시도가_바뀐_시군구의_옛_코드는_바뀐_시도로_찾는다() {
		assertThat(SidoNames.movedFrom("47720")).contains("대구광역시");
		assertThat(SidoNames.movedFrom("27720")).isEmpty();
		assertThat(SidoNames.movedFrom("41135")).isEmpty();
		assertThat(SidoNames.movedFrom(null)).isEmpty();
	}

	@Test
	void 주소는_첫_단어로_바꾼다() {
		assertThat(SidoNames.fromAddress("서울 강남구 테헤란로 152")).contains("서울특별시");
		assertThat(SidoNames.fromAddress("  강원도   춘천시 중앙로 1")).contains("강원특별자치도");
		assertThat(SidoNames.fromAddress("해운대 센텀로 1")).isEmpty();
		assertThat(SidoNames.fromAddress("")).isEmpty();
		assertThat(SidoNames.fromAddress(null)).isEmpty();
	}
}
