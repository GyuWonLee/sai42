package a509.sai42.company.profile.collect;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import a509.sai42.company.profile.SidoNames;

/**
 * 시도·시군구(항목 사전 v2 headquartersRegion 형식). 코드는 출처가 줄 때만 채우고, 이름으로 코드를 추정하지 않는다.
 * 시도 이름은 정식 명칭으로 맞춘다({@link SidoNames}, 모르면 원문).
 *
 * @param sidoCode     시도 코드(행정구역 코드 앞 2자리). 모르면 null
 * @param sigunguCode  시군구 코드(행정구역 코드 5자리). 모르면 null
 * @param sidoConflict 나라장터 지역 이름과 코드의 시·도가 달라 시·도를 비웠는지. 지점 값에 표시해 주소로 시·도를 다시 읽지 않게 한다
 *                     (본사는 값을 비워 금융위 값으로 넘어간다)
 */
record Region(String sidoCode, String sidoName, String sigunguCode, String sigunguName, boolean sidoConflict) {

	Region(String sidoCode, String sidoName, String sigunguCode, String sigunguName) {
		this(sidoCode, sidoName, sigunguCode, sigunguName, false);
	}

	/**
	 * 주소·지역 이름 앞부분의 시도·시군구 이름. "경기도 성남시 분당구 ..."는 시군구 "성남시 분당구"이고 그 뒤(동·도로명)는 버린다.
	 */
	static Region ofName(String text) {
		String[] tokens = text.strip().split("\\s+");
		// 시·도 이름은 정식 명칭으로 맞춘다("서울"·"강원도" → 서울특별시·강원특별자치도). 모르는 첫 단어는 원문 그대로 둔다
		String sido = SidoNames.normalize(tokens[0]).orElse(tokens[0]);
		if (tokens.length < 2) {
			return new Region(null, sido, null, null);
		}
		String sigungu = tokens[1];
		if (tokens.length > 2 && tokens[1].endsWith("시") && tokens[2].endsWith("구")) {
			sigungu = String.join(" ", Arrays.copyOfRange(tokens, 1, 3));
		}
		return new Region(null, sido, null, sigungu);
	}

	/**
	 * 나라장터 지역(rgnCd 5자리 + rgnNm). 코드가 5자리 숫자가 아니면 코드는 비운다. 시·도 이름은 이름과 코드가 어긋나지 않게 정한다.
	 * <ol>
	 *   <li>시·도가 바뀐 시·군·구의 옛 코드면 이름 표기와 상관없이 바뀐 시·도를 쓰고 시·도 코드는 비운다
	 *       (군위군 47720: "대구 군위군"·"대구광역시 군위군" → 대구광역시)</li>
	 *   <li>이름(정식·옛 이름·줄임말)과 코드의 시·도가 같으면 그대로, 다르면 어느 쪽인지 단정하지 않고 시·도 이름·코드를 비운다</li>
	 *   <li>이름을 못 읽으면(없음·모르는 이름·겹치는 "광주") 코드의 시·도를 쓴다(41610 "광주 경안동" → 경기도)</li>
	 *   <li>코드의 시·도를 모르면 이름으로 정한 값을 쓴다</li>
	 * </ol>
	 */
	static Region ofCode(String regionCode, String regionName) {
		Region named = regionName == null ? new Region(null, null, null, null) : ofName(regionName);
		if (regionCode == null || !regionCode.matches("\\d{5}")) {
			return named;
		}
		Optional<String> moved = SidoNames.movedFrom(regionCode);
		if (moved.isPresent()) {
			return new Region(null, moved.get(), regionCode, named.sigunguName());
		}
		String sidoCode = regionCode.substring(0, 2);
		Optional<String> byCode = SidoNames.fromCode(sidoCode);
		Optional<String> byName = SidoNames.fromAddress(regionName);
		if (byName.isPresent() && byCode.isPresent()) {
			return byName.equals(byCode) ? new Region(sidoCode, byName.get(), regionCode, named.sigunguName())
				: new Region(null, null, regionCode, named.sigunguName(), true);
		}
		if (byCode.isPresent()) {
			return new Region(sidoCode, byCode.get(), regionCode, named.sigunguName());
		}
		return new Region(sidoCode, named.sidoName(), regionCode, named.sigunguName());
	}

	String name() {
		if (sidoName == null) {
			return null;
		}
		return sigunguName == null ? sidoName : sidoName + " " + sigunguName;
	}

	Map<String, Object> toValue() {
		Map<String, Object> value = new LinkedHashMap<>();
		value.put("sidoCode", sidoCode);
		value.put("sidoName", sidoName);
		value.put("sigunguCode", sigunguCode);
		value.put("sigunguName", sigunguName);
		value.put("validFrom", null);
		// 충돌일 때만 넣는다(평소 값·해시는 그대로)
		if (sidoConflict) {
			value.put("sidoConflict", true);
		}
		return value;
	}
}
