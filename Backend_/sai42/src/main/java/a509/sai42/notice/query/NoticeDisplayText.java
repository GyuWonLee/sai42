package a509.sai42.notice.query;

import java.util.regex.Pattern;

/**
 * 화면 응답용 글 정리. 저장된 원문·결과는 그대로 두고 내려줄 때만 바꾼다(분석 입력·해시에는 쓰지 않는다).
 * <ul>
 *   <li>HWP 원문의 U+0001처럼 띄어쓰기 자리에 남은 제어문자(U+0000~U+001F·DEL·C1, 탭·줄바꿈·CR 제외)는 공백 하나로 바꾸고 앞뒤 공백과
 *       합친다. 줄 처음·끝이면 지운다. 새로 저장되는 과업 글에 쓰는 규칙과 같다.</li>
 *   <li>이름 맨 앞의 글머리 기호("○", "-", "※" 등)는 이름에서만 뗀다. "1.", "가." 같은 번호는 남긴다.</li>
 *   <li>글자·숫자가 하나도 없는 이름("-----" 같은 원문 구분선)은 이름으로 보지 않는다.</li>
 *   <li>과업 이름은 끝 마침표 하나를 떼고, 요구사항 정의서 표의 항목 이름 칸("요구사항 ID", "상세 설명" 등)뿐인 이름과
 *       원문 목차·항목 번호로 시작하는 이름("VII. 별첨", "3. …", "가. …")은 과업으로 보지 않는다.</li>
 * </ul>
 */
public final class NoticeDisplayText {

	private static final String CONTROL = "(?:[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F-\\x9F]+[ ]*)+";
	private static final Pattern TRAILING = Pattern.compile("[ ]*" + CONTROL + "(?=[\\r\\n]|\\z)");
	private static final Pattern LEADING = Pattern.compile("((?:^|(?<=[\\r\\n]))[ ]*)" + CONTROL);
	private static final Pattern INSIDE = Pattern.compile("[ ]*" + CONTROL);
	private static final Pattern LEADING_BULLET = Pattern.compile("^[○●◎◇◆□■▣▪▫◦•·ㆍ※▶►▷▸*\\-]+\\s*");
	/** 이름 끝 마침표 하나(반각 ".", 전각 "．", "。"). "..." 말줄임은 남긴다. */
	private static final Pattern TRAILING_PERIOD = Pattern.compile("(?<![.．。])[.．。]$");
	/** 요구사항 표의 항목 이름 칸이 내용 끝에 붙은 것("… 요구사항 분류"). */
	private static final Pattern TRAILING_HEADER = Pattern.compile("\\s+요구사항\\s*(?:분류|ID|고유번호|명칭|명)$", Pattern.CASE_INSENSITIVE);
	private static final Pattern WHITESPACE = Pattern.compile("\\s+");
	/** 원문 목차·항목 번호로 시작하는 줄("VII. 별첨", "3. …", "가. …", "(1) …"). 과업 목록에서는 제목·조각으로 보고 뺀다. ③ 같은 동그라미 번호는 남긴다. */
	private static final Pattern NUMBERED_HEADING = Pattern.compile(
		"^\\(?(?:[IVXivx]{1,5}|[ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩⅪⅫ]|\\d{1,3}|[가나다라마바사아자차카타파하])\\s*[.)]\\s*");
	/** 요구사항 정의서 표의 항목 이름 칸(공백 없이·소문자로 비교). 구조화가 이 칸을 과업 이름으로 가져온 경우 과업으로 보지 않는다. */
	private static final java.util.Set<String> TABLE_HEADERS = java.util.Set.of(
		"요구사항분류", "요구사항id", "요구사항고유번호", "요구사항명", "요구사항명칭", "요구사항정의", "요구사항세부내용", "요구사항출처",
		"관련요구사항", "보안요구사항", "상세설명", "세부내용", "세부사항", "정의", "산출정보", "비고", "구분", "내용");

	private NoticeDisplayText() {
	}

	/** 제어문자를 공백으로 바꾼 글. 줄 구조(줄바꿈)는 남긴다. null이면 null. */
	public static String text(String value) {
		if (value == null) {
			return null;
		}
		String s = TRAILING.matcher(value).replaceAll("");
		s = LEADING.matcher(s).replaceAll("$1");
		return INSIDE.matcher(s).replaceAll(" ");
	}

	/**
	 * 한 줄 이름(과업 이름): 제어문자 정리, 앞뒤 공백 제거, 맨 앞 글머리 기호와 끝 마침표 하나 제거("…구축." → "…구축"),
	 * 끝에 붙은 요구사항 표 항목 이름 제거("… 요구사항 분류"). 글자·숫자가 없거나 표 항목 이름뿐이면 null.
	 */
	public static String name(String value) {
		String s = withoutBullet(value);
		if (s == null) {
			return null;
		}
		s = TRAILING_PERIOD.matcher(s).replaceFirst("").strip();
		String cut = TRAILING_HEADER.matcher(s).replaceFirst("").strip();
		if (!cut.equals(s) && hasLetterOrDigit(cut)) {
			s = TRAILING_PERIOD.matcher(cut).replaceFirst("").strip();
		}
		return hasLetterOrDigit(s) && !tableHeader(s) && !numberedHeading(s) ? s : null;
	}

	/**
	 * 과업 표에서 뺄 이름인지: 글자·숫자가 하나도 없거나("-----"), 요구사항 표 항목 이름뿐이거나("요구사항 ID"),
	 * 원문 목차·항목 번호로 시작하는 것("VII. 별첨", "3. …", "가. …"). null(이름 모름)은 빼지 않는다.
	 */
	public static boolean placeholder(String title) {
		if (title == null) {
			return false;
		}
		String s = withoutBullet(title);
		s = TRAILING_PERIOD.matcher(s).replaceFirst("").strip();
		return !hasLetterOrDigit(s) || tableHeader(s) || numberedHeading(s);
	}

	private static boolean numberedHeading(String s) {
		return NUMBERED_HEADING.matcher(s).find();
	}

	private static boolean tableHeader(String s) {
		return TABLE_HEADERS.contains(WHITESPACE.matcher(s).replaceAll("").toLowerCase(java.util.Locale.ROOT));
	}

	private static boolean hasLetterOrDigit(String s) {
		return s.codePoints().anyMatch(Character::isLetterOrDigit);
	}

	/** 화면에 한 칸으로 보이는 글(조건 문장·제출 서류 이름 등): 글머리 기호만 떼고 끝 마침표는 둔다. 글자·숫자가 없으면 {@link #text} 결과를 쓴다. */
	public static String label(String value) {
		String s = withoutBullet(value);
		return s == null || s.codePoints().noneMatch(Character::isLetterOrDigit) ? text(value) : s;
	}

	private static String withoutBullet(String value) {
		String s = text(value);
		return s == null ? null : LEADING_BULLET.matcher(s.strip()).replaceFirst("").strip();
	}
}
