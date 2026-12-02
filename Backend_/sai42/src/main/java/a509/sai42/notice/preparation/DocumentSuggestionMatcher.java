package a509.sai42.notice.preparation;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * PRE-003B 보관 자료 자동 연결 <b>제안</b> 규칙 v1(순수 함수). 확정은 사용자가 한다(기능명세: 자동 매칭만으로 연결을 확정하지 않음).
 *
 * <ul>
 *   <li><b>이름 일치</b>(강함): 준비 항목 제목의 서류 이름(공백·괄호·"사본" 등 제외)이 문서 이름에 들어 있으면 0.7.
 *       제목 전체가 아니어도 3글자 이상 낱말이 문서 이름에 있으면 0.5.</li>
 *   <li><b>유형 일치</b>(약함): 항목 제목·설명의 낱말로 기대 문서 유형(BE1 {@code d_company_documents_document_type})을 정하고
 *       같은 유형이면 0.3.</li>
 *   <li>점수 = 이름 + 유형(최대 1). 0이면 제안하지 않는다. 한 항목에 최대 {@value #MAX_PER_ITEM}건, 점수·최근 업로드 순.</li>
 *   <li>2차(PRE-003B 2차, {@link DocumentValidityJudge}): 공고 마감일 기준 만료·시작 전·서류상 기업명 불일치 문서는 서비스가
 *       후보에서 미리 뺀다(이 클래스는 이름·유형 점수만).</li>
 * </ul>
 */
final class DocumentSuggestionMatcher {

	static final String RULES_VERSION = "pre003b-name-type-validity/v2";
	static final int MAX_PER_ITEM = 5;

	private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");
	private static final Set<String> STOP_WORDS = Set.of("사본", "원본", "제출", "서류", "증빙", "자료", "1부", "각1부",
		"파일", "첨부", "등", "및", "또는", "필수", "선택", "해당자", "해당시", "경우");

	/** 기대 유형 낱말(항목 제목·설명에 들어 있으면 그 유형). 순서대로 첫 일치만 쓰지 않고 모두 모은다. */
	private static final Map<String, List<String>> TYPE_WORDS = Map.of(
		"PROJECT_EVIDENCE", List.of("실적", "수행", "계약서", "준공", "납품", "용역완료", "사업수행"),
		"CERTIFICATE", List.of("인증", "확인서", "등록증", "면허", "증명서", "허가증", "자격증", "지정서"),
		"FINANCIAL", List.of("재무", "신용평가", "결산", "손익", "대차", "납세", "완납", "세무"),
		"PORTFOLIO", List.of("회사소개", "포트폴리오", "소개서", "브로셔"));

	private DocumentSuggestionMatcher() {
	}

	record Document(UUID id, String name, String documentType, java.time.Instant uploadedAt) {
	}

	/**
	 * @param reasons NAME_EXACT(제목 서류 이름 포함) / NAME_TOKEN(제목 낱말 포함) / TYPE(기대 유형 일치)
	 */
	record Suggestion(UUID documentId, BigDecimal score, List<String> reasons) {
	}

	static List<Suggestion> suggest(String title, String description, List<Document> documents, Set<UUID> excluded) {
		String normalizedTitle = compact(title);
		List<String> tokens = tokens(title);
		Set<String> expectedTypes = expectedTypes(title + " " + (description == null ? "" : description));
		List<Scored> scored = new ArrayList<>();
		for (Document d : documents) {
			if (excluded.contains(d.id())) {
				continue;
			}
			String name = compact(d.name());
			double score = 0;
			List<String> reasons = new ArrayList<>();
			if (normalizedTitle.length() >= 3 && name.contains(normalizedTitle)) {
				score += 0.7;
				reasons.add("NAME_EXACT");
			} else if (tokens.stream().anyMatch(t -> t.length() >= 3 && name.contains(t))) {
				score += 0.5;
				reasons.add("NAME_TOKEN");
			}
			if (expectedTypes.contains(d.documentType())) {
				score += 0.3;
				reasons.add("TYPE");
			}
			if (score > 0) {
				scored.add(new Scored(d, Math.min(1.0, score), reasons));
			}
		}
		return scored.stream()
			.sorted(Comparator.comparingDouble(Scored::score).reversed()
				.thenComparing(s -> s.document().uploadedAt(), Comparator.nullsLast(Comparator.reverseOrder())))
			.limit(MAX_PER_ITEM)
			.map(s -> new Suggestion(s.document().id(), BigDecimal.valueOf(s.score()).setScale(5, RoundingMode.HALF_UP),
				List.copyOf(s.reasons())))
			.toList();
	}

	private record Scored(Document document, double score, List<String> reasons) {
	}

	static Set<String> expectedTypes(String text) {
		String t = compact(text);
		Set<String> types = new LinkedHashSet<>();
		TYPE_WORDS.forEach((type, words) -> {
			if (words.stream().anyMatch(t::contains)) {
				types.add(type);
			}
		});
		return types;
	}

	/** 제목 낱말(불용어·1~2글자 제외, 소문자·NFC). */
	static List<String> tokens(String title) {
		if (title == null) {
			return List.of();
		}
		List<String> tokens = new ArrayList<>();
		for (String raw : NON_WORD.split(normalize(title))) {
			if (raw.length() >= 2 && !STOP_WORDS.contains(raw)) {
				tokens.add(raw);
			}
		}
		return tokens;
	}

	/** 공백·문장부호·불용어를 뺀 비교용 문자열(확장자 제외). */
	static String compact(String text) {
		if (text == null) {
			return "";
		}
		String s = normalize(text).replaceAll("\\.[a-z0-9]{2,5}$", "");
		StringBuilder out = new StringBuilder();
		for (String raw : NON_WORD.split(s)) {
			if (!STOP_WORDS.contains(raw)) {
				out.append(raw);
			}
		}
		return out.toString();
	}

	private static String normalize(String text) {
		return Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT).strip();
	}
}
