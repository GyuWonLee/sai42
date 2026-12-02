package a509.sai42.company.profile;

import java.util.Map;
import java.util.Optional;

import a509.sai42.common.region.Provinces;

/**
 * 기업 소재지 시·도 이름을 정식 명칭으로 바꾼다(`company` 저장 때만). 공용 {@link Provinces}의 정식·옛 이름에 더해
 * 주소·회원 입력에 흔한 줄임말("서울", "경기" 등)도 받는다. 줄임말은 공용 표에 넣지 않는다(공고 지역 필터·`analysis` 판정 동작이 바뀐다).
 */
public final class SidoNames {

	// 줄임말 → 정식 명칭. "광주"·"광주시"는 경기도 광주시와 겹쳐 넣지 않는다(원문 그대로 두고 `analysis` 모듈은 원문 확인)
	private static final Map<String, String> SHORT_NAMES = Map.ofEntries(
		Map.entry("서울", "서울특별시"), Map.entry("서울시", "서울특별시"),
		Map.entry("부산", "부산광역시"), Map.entry("부산시", "부산광역시"),
		Map.entry("대구", "대구광역시"), Map.entry("대구시", "대구광역시"),
		Map.entry("인천", "인천광역시"), Map.entry("인천시", "인천광역시"),
		Map.entry("대전", "대전광역시"), Map.entry("대전시", "대전광역시"),
		Map.entry("울산", "울산광역시"), Map.entry("울산시", "울산광역시"),
		Map.entry("세종", "세종특별자치시"), Map.entry("세종시", "세종특별자치시"),
		Map.entry("경기", "경기도"),
		Map.entry("강원", "강원특별자치도"),
		Map.entry("충북", "충청북도"), Map.entry("충남", "충청남도"),
		Map.entry("전북", "전북특별자치도"), Map.entry("전남", "전라남도"),
		Map.entry("경북", "경상북도"), Map.entry("경남", "경상남도"),
		Map.entry("제주", "제주특별자치도"), Map.entry("제주도", "제주특별자치도"));

	// 행정구역 시·도 코드(나라장터 지역 코드 앞 2자리) → 정식 명칭. 강원·전북은 옛 코드(42·45)와 새 코드(51·52)를 모두 받는다
	private static final Map<String, String> BY_CODE = Map.ofEntries(
		Map.entry("11", "서울특별시"), Map.entry("26", "부산광역시"), Map.entry("27", "대구광역시"),
		Map.entry("28", "인천광역시"), Map.entry("29", "광주광역시"), Map.entry("30", "대전광역시"),
		Map.entry("31", "울산광역시"), Map.entry("36", "세종특별자치시"), Map.entry("41", "경기도"),
		Map.entry("42", "강원특별자치도"), Map.entry("51", "강원특별자치도"),
		Map.entry("43", "충청북도"), Map.entry("44", "충청남도"),
		Map.entry("45", "전북특별자치도"), Map.entry("52", "전북특별자치도"),
		Map.entry("46", "전라남도"), Map.entry("47", "경상북도"), Map.entry("48", "경상남도"),
		Map.entry("50", "제주특별자치도"));

	// 시·도가 바뀐 시·군·구의 옛 코드(행정구역 코드 5자리) → 바뀐 시·도 정식 명칭. 원천이 옛 코드를 줄 수 있다
	private static final Map<String, String> MOVED_BY_CODE = Map.of(
		// 군위군: 2023-07-01 경상북도(47720) → 대구광역시(27720)
		"47720", "대구광역시");

	private SidoNames() {
	}

	/** 시·도가 바뀐 시·군·구의 옛 코드(5자리)면 지금의 시·도 정식 명칭. 아니면 empty. */
	public static Optional<String> movedFrom(String regionCode) {
		return regionCode == null ? Optional.empty() : Optional.ofNullable(MOVED_BY_CODE.get(regionCode));
	}

	/** 행정구역 시·도 코드(2자리) → 정식 명칭. 모르는 코드면 empty. */
	public static Optional<String> fromCode(String sidoCode) {
		return sidoCode == null ? Optional.empty() : Optional.ofNullable(BY_CODE.get(sidoCode));
	}

	/** 시·도 이름(한 단어) → 정식 명칭. 정식·옛 이름·줄임말이 아니면 empty. */
	public static Optional<String> normalize(String name) {
		if (name == null) {
			return Optional.empty();
		}
		String value = name.strip();
		// 한 단어만 받는다(하위 지역이 붙은 원문은 fromAddress로)
		if (value.indexOf(' ') >= 0) {
			return Optional.empty();
		}
		return Provinces.canonicalOf(value).or(() -> Optional.ofNullable(SHORT_NAMES.get(value)));
	}

	/** 주소 첫 단어의 정식 명칭. 모르면 empty. */
	public static Optional<String> fromAddress(String address) {
		return address == null ? Optional.empty() : normalize(address.strip().split("\\s+", 2)[0]);
	}
}
