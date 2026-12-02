package a509.sai42.notice.classification;

import java.util.Set;

/**
 * 공고 버전 TECH 분류 상태(DB-15, BE3 11-07 확정 3값).
 *
 * <ul>
 *   <li>{@link #READY}: 124 행이 있고 코드표 버전이 현재 코드표와 호환. 코드 {@code []}도 정상 0건으로 READY다.</li>
 *   <li>{@link #NOT_READY}: 124 행이 없음(분류 미실행·백필 전).</li>
 *   <li>{@link #UNKNOWN}: 행은 있으나 코드표 버전이 현재 코드표(BE1 059 코드표 v1)와 다르고 BE2가 호환을 선언하지 않음.
 *       코드 의미가 다를 수 있어 매칭에 쓰지 않는다.</li>
 * </ul>
 * <p>BE3는 NOT_READY·UNKNOWN을 접수 오류로, READY+빈 집합을 정상 0건으로 처리한다. 판정은 BE2가 한다.</p>
 */
public enum NoticeClassificationStatus {

	READY, NOT_READY, UNKNOWN;

	/** 현재 코드표(059, V202611031500_02). 분류 규칙 버전 문자열 안의 "tech-fields/…" 부분과 비교한다. */
	public static final String CURRENT_CODE_TABLE = "tech-fields/V202611031500_02";

	/** BE2가 현재 코드표와 호환을 선언한 코드표 버전. 코드표가 바뀌어도 코드 의미가 같으면 여기에 더한다. */
	static final Set<String> COMPATIBLE_CODE_TABLES = Set.of(CURRENT_CODE_TABLE);

	/** SQL 조건(별칭 {@code c} = opportunity_classifications): 호환 코드표로 만든 분류인지. */
	public static final String COMPATIBLE_SQL = "(" + String.join(" OR ",
		COMPATIBLE_CODE_TABLES.stream().sorted().map(v -> "c.rules_version LIKE '%+" + v + "'").toList()) + ")";

	/**
	 * @param rulesVersion 124 rules_version. 행이 없으면 null
	 */
	public static NoticeClassificationStatus of(String rulesVersion) {
		if (rulesVersion == null) {
			return NOT_READY;
		}
		return COMPATIBLE_CODE_TABLES.contains(codeTable(rulesVersion)) ? READY : UNKNOWN;
	}

	/** 규칙 버전 "규칙/v1+tech-fields/V…"에서 코드표 부분. 없으면 null. */
	static String codeTable(String rulesVersion) {
		int plus = rulesVersion.lastIndexOf('+');
		return plus < 0 ? null : rulesVersion.substring(plus + 1);
	}
}
