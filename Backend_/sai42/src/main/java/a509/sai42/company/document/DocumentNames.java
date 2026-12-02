package a509.sai42.company.document;

/**
 * 업로드 파일 이름 정리. 원본 이름은 표시·검색에만 쓰고 저장 키에는 넣지 않는다.
 */
final class DocumentNames {

	static final int MAX_LENGTH = 255;
	// 원본 이름이 비어 있을 때 쓰는 이름
	private static final String UNNAMED = "이름 없는 문서";

	private DocumentNames() {
	}

	/**
	 * 경로 부분과 제어 문자를 지우고 255자로 자른다. 비면 기본 이름.
	 */
	static String original(String raw) {
		if (raw == null) {
			return UNNAMED;
		}
		String cleaned = clean(raw.substring(Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\')) + 1));
		return cleaned.isEmpty() ? UNNAMED : cleaned;
	}

	/**
	 * 표시 이름. 제어 문자를 지우고, 비면 null(원본 이름을 쓴다).
	 */
	static String display(String raw) {
		if (raw == null) {
			return null;
		}
		String cleaned = clean(raw);
		return cleaned.isEmpty() ? null : cleaned;
	}

	// 제어 문자를 지우고 앞뒤 공백을 없앤 뒤 문자 단위로 자른다(한글·이모지 중간에서 끊지 않게)
	private static String clean(String raw) {
		String name = raw.replaceAll("\\p{Cntrl}", "").strip();
		return name.codePointCount(0, name.length()) <= MAX_LENGTH ? name
			: name.substring(0, name.offsetByCodePoints(0, MAX_LENGTH));
	}
}
