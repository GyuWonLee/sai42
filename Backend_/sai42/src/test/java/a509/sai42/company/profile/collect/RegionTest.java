package a509.sai42.company.profile.collect;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * 수집 주소·지역 이름의 시·도 이름은 정식 명칭으로, 모르면 원문 그대로. 코드는 나라장터가 줄 때만.
 */
class RegionTest {

	@Test
	void 시도_이름을_정식_명칭으로_맞추고_시군구는_그대로_둔다() {
		assertThat(Region.ofName("서울 강남구 테헤란로 152"))
			.isEqualTo(new Region(null, "서울특별시", null, "강남구"));
		assertThat(Region.ofName("강원도 춘천시 중앙로 1"))
			.isEqualTo(new Region(null, "강원특별자치도", null, "춘천시"));
		assertThat(Region.ofName("경기도 성남시 분당구 판교로 1"))
			.isEqualTo(new Region(null, "경기도", null, "성남시 분당구"));
		assertThat(Region.ofName("전북")).isEqualTo(new Region(null, "전북특별자치도", null, null));
	}

	@Test
	void 모르는_첫_단어는_원문_그대로_둔다() {
		assertThat(Region.ofName("해운대 센텀로 1")).isEqualTo(new Region(null, "해운대", null, "센텀로"));
	}

	@Test
	void 나라장터는_코드를_그대로_두고_이름만_정식_명칭으로_맞춘다() {
		assertThat(Region.ofCode("41135", "경기 성남시 분당구"))
			.isEqualTo(new Region("41", "경기도", "41135", "성남시 분당구"));
		assertThat(Region.ofCode("abc", "서울 강남구")).isEqualTo(new Region(null, "서울특별시", null, "강남구"));
	}

	@Test
	void 코드의_시도를_알면_이름은_코드에서_정하고_겹치는_광주는_코드_없이는_원문_그대로_둔다() {
		// 경기도 광주시(41610)를 줄임말 "광주"로 광주광역시로 바꾸면 코드 41과 이름이 어긋난다
		assertThat(Region.ofCode("41610", "광주 경안동"))
			.isEqualTo(new Region("41", "경기도", "41610", "경안동"));
		assertThat(Region.ofCode("29110", "광주 동구")).isEqualTo(new Region("29", "광주광역시", "29110", "동구"));
		// 강원·전북은 옛 코드도 받는다
		assertThat(Region.ofCode("42110", "강원도 춘천시").sidoName()).isEqualTo("강원특별자치도");
		assertThat(Region.ofCode("52111", "전북 전주시").sidoName()).isEqualTo("전북특별자치도");
		assertThat(Region.ofCode("27720", "대구 군위군"))
			.isEqualTo(new Region("27", "대구광역시", "27720", "군위군"));
		// 모르는 코드면 이름으로 정한다
		assertThat(Region.ofCode("99999", "서울 강남구")).isEqualTo(new Region("99", "서울특별시", "99999", "강남구"));
		// 코드가 없으면 "광주"는 모호해 원문 그대로(`analysis` 모듈은 원문 확인)
		assertThat(Region.ofName("광주 경안동")).isEqualTo(new Region(null, "광주", null, "경안동"));
	}

	@Test
	void 시도가_바뀐_옛_코드는_이름_표기와_상관없이_바뀐_시도로_정한다() {
		// 군위군: 2023-07-01 경상북도 47720 → 대구광역시 27720. 정식 명칭·줄임말 모두 같은 결과
		Region expected = new Region(null, "대구광역시", "47720", "군위군");
		assertThat(Region.ofCode("47720", "대구광역시 군위군")).isEqualTo(expected);
		assertThat(Region.ofCode("47720", "대구 군위군")).isEqualTo(expected);
		assertThat(Region.ofCode("47720", "경상북도 군위군")).isEqualTo(expected);
	}

	@Test
	void 이름과_코드의_시도가_다르면_단정하지_않고_시도_이름과_코드를_비우고_충돌을_표시한다() {
		Region conflict = new Region(null, null, "41135", "강남구", true);
		assertThat(Region.ofCode("41135", "서울 강남구")).isEqualTo(conflict);
		assertThat(Region.ofCode("41135", "서울특별시 강남구")).isEqualTo(conflict);
		assertThat(conflict.toValue()).containsEntry("sidoConflict", true).containsEntry("sidoName", null);
		// 평소에는 충돌 칸이 없다(기존 값 모양 그대로)
		assertThat(Region.ofCode("41135", "경기 성남시 분당구").toValue()).doesNotContainKey("sidoConflict");
	}
}
