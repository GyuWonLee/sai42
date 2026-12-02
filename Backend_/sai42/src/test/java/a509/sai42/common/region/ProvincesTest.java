package a509.sai42.common.region;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 공용 시·도 표. 값은 공고 지역 필터의 예전 표와 같아야 하고, `analysis` 판정기가 기대하는 매칭 규칙을 지킨다.
 */
class ProvincesTest {

	@Test
	void 정식_명칭_17개와_옛_이름은_공고_지역_필터의_예전_표와_같다() {
		assertThat(Provinces.canonicalNames()).containsExactly("서울특별시", "부산광역시", "대구광역시", "인천광역시", "광주광역시",
			"대전광역시", "울산광역시", "세종특별자치시", "경기도", "충청북도", "충청남도", "전라남도", "경상북도", "경상남도", "제주특별자치도",
			"강원특별자치도", "전북특별자치도");
		assertThat(Provinces.sourceNames("강원특별자치도")).containsExactly("강원특별자치도", "강원도");
		assertThat(Provinces.sourceNames("전북특별자치도")).containsExactly("전북특별자치도", "전라북도");
		for (String name : Provinces.canonicalNames()) {
			if (!List.of("강원특별자치도", "전북특별자치도").contains(name)) {
				assertThat(Provinces.sourceNames(name)).containsExactly(name);
			}
		}
		assertThatThrownBy(() -> Provinces.sourceNames("강원도")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 정식_명칭만_정식_명칭이다() {
		assertThat(Provinces.isCanonical("서울특별시")).isTrue();
		assertThat(Provinces.isCanonical("강원도")).isFalse();
		assertThat(Provinces.isCanonical("서울")).isFalse();
		assertThat(Provinces.isCanonical("경기도 수원시")).isFalse();
		assertThat(Provinces.isCanonical(null)).isFalse();
	}

	@Test
	void 같은_이름이나_이름_공백으로_시작하면_그_시도이고_줄임말은_해석하지_않는다() {
		assertThat(Provinces.canonicalOf("서울특별시")).contains("서울특별시");
		assertThat(Provinces.canonicalOf(" 경기도 수원시 ")).contains("경기도");
		// `analysis` 판정 조건 1: 옛 이름 + 하위 지역도 정식 명칭
		assertThat(Provinces.canonicalOf("전라북도 전주시")).contains("전북특별자치도");
		assertThat(Provinces.canonicalOf("강원도 춘천시")).contains("강원특별자치도");
		assertThat(Provinces.canonicalOf("강원도")).contains("강원특별자치도");
		// `analysis` 판정 조건 3: 줄임말은 바꾸지 않는다(줄임말 변환은 `company` 저장 때만)
		assertThat(Provinces.canonicalOf("서울")).isEmpty();
		assertThat(Provinces.canonicalOf("서울시 강남구")).isEmpty();
		// 공백 없이 붙은 이름은 하위 지역이 아니다
		assertThat(Provinces.canonicalOf("경기도청")).isEmpty();
		assertThat(Provinces.canonicalOf(null)).isEmpty();
	}

	@Test
	void 시도_이름_그_자체는_옛_이름도_포함하고_하위_지역은_아니다() {
		assertThat(Provinces.isProvinceName("경기도")).isTrue();
		// `analysis` 판정 조건 2: 옛 이름도 시·도 이름
		assertThat(Provinces.isProvinceName("강원도")).isTrue();
		assertThat(Provinces.isProvinceName("전라북도")).isTrue();
		assertThat(Provinces.isProvinceName(" 전북특별자치도 ")).isTrue();
		assertThat(Provinces.isProvinceName("경기도 수원시")).isFalse();
		assertThat(Provinces.isProvinceName("서울")).isFalse();
		assertThat(Provinces.isProvinceName(null)).isFalse();
	}
}
