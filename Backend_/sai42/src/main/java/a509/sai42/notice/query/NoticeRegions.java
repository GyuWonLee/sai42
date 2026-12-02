package a509.sai42.notice.query;

import java.util.ArrayList;
import java.util.List;

import a509.sai42.common.region.Provinces;

/**
 * 공고 목록 참가 가능 지역 필터(7.1 {@code region}, NTC-008)의 값과 원천 지역명 매칭 규칙(BE2, 2026-11-05).
 *
 * <ul>
 *   <li><b>값</b>: 17개 시·도 정식 명칭. 그 밖의 값은 422.</li>
 *   <li><b>매칭</b>: 공고의 참가 가능 지역(020 {@code region_name}, 나라장터 {@code prtcptPsblRgnNm} 원문)이 그 시·도 이름과 같거나
 *       {@code "시·도 이름 + 공백"}으로 시작하면(하위 지역) 그 시·도에 속한다. 원천이 옛 이름을 쓸 수 있어 강원도↔강원특별자치도,
 *       전라북도↔전북특별자치도는 같은 시·도로 본다.</li>
 *   <li>시·도 표는 {@link Provinces}를 쓴다(동작은 예전 표와 같다).</li>
 * </ul>
 */
public final class NoticeRegions {

	private NoticeRegions() {
	}

	static boolean isSupported(String value) {
		return Provinces.isCanonical(value);
	}

	/** 선택한 시·도들의 원천 지역명 LIKE 패턴(정확히 같은 이름, 하위 지역 "이름 %"). */
	static List<String> likePatterns(List<String> selected) {
		List<String> patterns = new ArrayList<>();
		for (String province : selected) {
			for (String name : Provinces.sourceNames(province)) {
				patterns.add(name);
				patterns.add(name + " %");
			}
		}
		return patterns;
	}
}
