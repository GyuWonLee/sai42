package a509.sai42.company.affiliation;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 기업명 비교용 정규화(API 명세 6.2): 법인 표기·공백·기호 차이는 같은 이름으로 본다.
 * 정규화 후에도 다르면 가입을 막는다(422 COMPANY_NAME_MISMATCH).
 */
public final class CompanyNames {

	private static final Pattern LEGAL_FORMS = Pattern.compile(
		"주식회사|유한책임회사|유한회사|합자회사|합명회사|사단법인|재단법인|\\(주\\)|\\(유\\)|\\(사\\)|\\(재\\)|㈜|"
			+ "co\\.?\\s*,?\\s*ltd\\.?|inc\\.?|corp\\.?|corporation|company|limited");
	private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{N}]");
	private static final Pattern WHITESPACE = Pattern.compile("\\s+");

	private CompanyNames() {
	}

	public static String normalize(String name) {
		if (name == null) {
			return "";
		}
		String lower = name.toLowerCase(Locale.ROOT);
		return NON_WORD.matcher(LEGAL_FORMS.matcher(lower).replaceAll("")).replaceAll("");
	}

	/**
	 * 가입 전 사업자 확인(API 명세 6.3)에 보여줄 마스킹 상호. 공백을 정리한 뒤 첫 글자와 마지막 글자만 남기고,
	 * 길이가 드러나지 않게 가운데는 항상 *** 로 바꾼다. 예: 테스트기업 → 테***업. 1자는 *, 2자는 첫 글자 + *.
	 */
	public static String mask(String name) {
		if (name == null || name.isBlank()) {
			return null;
		}
		int[] chars = WHITESPACE.matcher(name.strip()).replaceAll(" ").codePoints().toArray();
		return switch (chars.length) {
			case 1 -> "*";
			case 2 -> new String(chars, 0, 1) + "*";
			default -> new String(chars, 0, 1) + "***" + new String(chars, chars.length - 1, 1);
		};
	}

	/**
	 * 둘 다 있을 때만 비교한다. 한쪽이 없으면 다르다고 보지 않는다.
	 */
	public static boolean differs(String inputName, String officialName) {
		if (inputName == null || officialName == null) {
			return false;
		}
		String input = normalize(inputName);
		String official = normalize(officialName);
		return !input.isEmpty() && !official.isEmpty() && !input.equals(official);
	}
}
