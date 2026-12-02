package a509.sai42.common.region;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 시·도 정식 명칭과 같은 시·도로 보는 옛 이름(`company`·`notice`·`analysis` 공용). 공고 참가 가능 지역 필터(공고 API 7.1), 지역 제한
 * 판정(`analysis`), 기업 소재지 정규화(`company`)가 같은 표를 쓴다.
 *
 * <ul>
 *   <li>정식 명칭 17개. 원천이 옛 이름을 쓸 수 있어 강원도→강원특별자치도, 전라북도→전북특별자치도로 본다.</li>
 *   <li>매칭: 원문이 이름(정식·옛)과 같거나 {@code "이름 + 공백"}으로 시작하면(하위 지역) 그 시·도다.</li>
 *   <li>"서울" 같은 줄임말은 여기 넣지 않는다. 넣으면 공고 지역 필터의 검색 패턴과 판정 결과가 바뀐다. 줄임말은 `company` 모듈 저장 때만 바꾼다.</li>
 * </ul>
 */
public final class Provinces {

	// 정식 명칭 → 같은 시·도로 보는 이름(정식 명칭 먼저, 그다음 옛 이름)
	private static final Map<String, List<String>> NAMES = names();
	private static final Map<String, String> CANONICAL_BY_NAME = canonicalByName();

	private Provinces() {
	}

	/** 정식 명칭 17개(표 순서). 예전 공고 지역 필터 표와 같은지 확인하는 테스트용. */
	static List<String> canonicalNames() {
		return List.copyOf(NAMES.keySet());
	}

	/** 정식 명칭인지(옛 이름·하위 지역은 아님). */
	public static boolean isCanonical(String name) {
		return name != null && NAMES.containsKey(name);
	}

	/**
	 * 정식 명칭이 원천에서 쓰일 수 있는 이름들(정식 명칭, 그다음 옛 이름).
	 *
	 * @throws IllegalArgumentException 정식 명칭이 아님
	 */
	public static List<String> sourceNames(String canonical) {
		List<String> names = NAMES.get(canonical);
		if (names == null) {
			throw new IllegalArgumentException("시·도 정식 명칭이 아닙니다: " + canonical);
		}
		return names;
	}

	/**
	 * 원문이 이름(정식·옛)과 같거나 "이름 + 공백"으로 시작하면 그 정식 명칭. 해석할 수 없으면(줄임말 포함) empty.
	 * 이름에는 공백이 없으므로 "첫 공백 앞 글자가 이름"과 같은 규칙이다.
	 */
	public static Optional<String> canonicalOf(String text) {
		if (text == null) {
			return Optional.empty();
		}
		String value = text.strip();
		int space = value.indexOf(' ');
		return Optional.ofNullable(CANONICAL_BY_NAME.get(space < 0 ? value : value.substring(0, space)));
	}

	/** 원문이 시·도 이름(정식·옛) 그 자체인지. 뒤에 시·군·구가 붙으면 false. */
	public static boolean isProvinceName(String text) {
		return text != null && CANONICAL_BY_NAME.containsKey(text.strip());
	}

	// 이름(정식·옛) → 정식 명칭
	private static Map<String, String> canonicalByName() {
		Map<String, String> map = new HashMap<>();
		NAMES.forEach((canonical, names) -> names.forEach(name -> map.put(name, canonical)));
		return Map.copyOf(map);
	}

	private static Map<String, List<String>> names() {
		Map<String, List<String>> map = new LinkedHashMap<>();
		for (String name : List.of("서울특별시", "부산광역시", "대구광역시", "인천광역시", "광주광역시", "대전광역시", "울산광역시",
			"세종특별자치시", "경기도", "충청북도", "충청남도", "전라남도", "경상북도", "경상남도", "제주특별자치도")) {
			map.put(name, List.of(name));
		}
		map.put("강원특별자치도", List.of("강원특별자치도", "강원도"));
		map.put("전북특별자치도", List.of("전북특별자치도", "전라북도"));
		// 순서를 지키는 읽기 전용 표(Map.copyOf는 순서를 지키지 않는다)
		return Collections.unmodifiableMap(map);
	}
}
