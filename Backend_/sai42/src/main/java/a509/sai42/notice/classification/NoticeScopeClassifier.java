package a509.sai42.notice.classification;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 공고 서비스 범위·TECH 관심 분야 규칙 분류 v1(NTC-002, BE2 잠정 2026-11-06). DB를 쓰지 않는 순수 계산이다.
 *
 * <ul>
 *   <li>입력: 공고명과 공공조달분류명(대·중·세). 공백을 지우고 대소문자를 무시해 키워드를 찾는다. 영문 약어(AI·IoT 등)는 앞뒤가
 *       영문자가 아닐 때만 맞는다.</li>
 *   <li>세부 코드: 코드표 v1(059, {@code V202611031500_02}) TECH 세부 19개. 일부 코드(유지관리·고도화·구축·네트워크·센서)는 같은 글에
 *       정보화 문맥 단어가 있을 때만 붙인다(시설 공사·장비 유지관리와 구분).</li>
 *   <li>그룹만: "인공지능"처럼 그룹은 분명하나 세부를 정할 수 없으면 그룹 코드만(GROUP_ONLY). 같은 그룹의 세부가 있으면 그룹만 코드는 빼고,
 *       세부에서 유도되는 부모 그룹도 따로 넣지 않는다.</li>
 *   <li>범위: 코드가 하나라도 있으면 IN_SERVICE_SCOPE. 코드는 없지만 강한 정보화 단어(소프트웨어·정보시스템·전산·정보화 등)나
 *       공공조달분류가 정보화 분류면 IN_SERVICE_SCOPE + 코드 없음(정상 미매칭). 약한 단어(시스템·플랫폼·디지털·데이터)만 있으면
 *       REVIEW_REQUIRED. 아무것도 없으면 OUT_OF_SERVICE_SCOPE.</li>
 *   <li>INDUSTRY 코드는 v1에서 붙이지 않는다(추천 매칭은 TECH만, BE3 기준).</li>
 * </ul>
 */
public final class NoticeScopeClassifier {

	/** 규칙 버전(코드표 버전 포함). 규칙·키워드를 바꾸면 올린다. */
	public static final String RULES_VERSION = "be2-notice-scope-keyword/v1+" + NoticeClassificationStatus.CURRENT_CODE_TABLE;

	private static final List<String> STRONG_IT = List.of("소프트웨어", "정보시스템", "전산", "정보화", "ict", "sw",
		"홈페이지", "누리집", "인공지능", "빅데이터", "클라우드", "정보보호", "정보보안");
	private static final List<String> WEAK_IT = List.of("시스템", "플랫폼", "디지털", "데이터", "스마트", "온라인", "웹");
	private static final List<String> IT_PROCUREMENT_CLASS = List.of("소프트웨어", "정보통신", "정보시스템", "컴퓨터",
		"데이터", "전산", "정보처리", "인공지능", "디지털");

	private static final List<Rule> RULES = List.of(
		detail("AI_CHATBOT", "AI", false, "챗봇", "챗gpt", "상담봇", "대화형ai", "ai상담"),
		detail("AI_GENERATIVE", "AI", false, "생성형", "llm", "거대언어", "초거대", "rag", "gpt"),
		detail("AI_DOCUMENT", "AI", false, "ocr", "문서인식", "광학문자", "지능형검색", "의미검색", "ai검색"),
		detail("AI_SPEECH_TRANSLATION", "AI", false, "음성인식", "음성합성", "stt", "tts", "자동번역", "기계번역", "통번역",
			"다국어", "회의록"),
		detail("AI_VISION", "AI", false, "영상분석", "지능형cctv", "지능형영상", "객체인식", "객체탐지", "이상행동", "영상판독",
			"영상인식", "비전ai"),
		detail("AI_PREDICTION", "AI", false, "예측모델", "수요예측", "위험예측", "추천모델", "추천알고리즘", "머신러닝", "딥러닝"),
		group("AI", "인공지능", "ai"),
		detail("DATA_BUILD", "DATA", false, "학습데이터", "학습용데이터", "라벨링", "데이터구축", "데이터가공", "데이터품질",
			"데이터수집"),
		detail("DATA_ANALYTICS", "DATA", false, "빅데이터", "데이터분석", "데이터플랫폼", "대시보드", "데이터허브", "통계분석시스템"),
		detail("DATA_OPEN", "DATA", false, "공공데이터", "오픈api", "openapi", "데이터개방", "데이터연계"),
		detail("DATA_GIS_TWIN", "DATA", false, "gis", "공간정보", "디지털트윈", "지리정보", "전자지도", "3차원지도"),
		group("DATA", "데이터베이스", "db구축"),
		detail("SW_SI", "SW_SYSTEM", true, "시스템구축", "정보시스템구축", "플랫폼구축", "정보화사업", "구축사업"),
		detail("SW_MAINTENANCE", "SW_SYSTEM", true, "유지관리", "유지보수", "운영지원", "위탁운영", "운영관리"),
		detail("SW_UPGRADE", "SW_SYSTEM", true, "고도화", "재구축", "기능개선"),
		detail("SW_WEB_MOBILE", "SW_SYSTEM", false, "홈페이지", "누리집", "웹사이트", "모바일앱", "앱개발", "앱구축",
			"어플리케이션", "웹접근성"),
		detail("SW_RPA", "SW_SYSTEM", false, "rpa", "업무자동화", "로봇프로세스"),
		detail("INFRA_CLOUD", "INFRA", false, "클라우드", "saas", "iaas", "paas"),
		detail("INFRA_SECURITY_OPS", "INFRA", false, "정보보호", "정보보안", "보안관제", "개인정보보호", "취약점", "모의해킹",
			"사이버보안", "보안컨설팅", "isms"),
		detail("INFRA_NETWORK", "INFRA", true, "네트워크", "통신망", "무선망", "와이파이", "wifi", "전산망", "5g"),
		detail("INFRA_IOT", "INFRA", true, "iot", "사물인터넷", "센서"));

	private NoticeScopeClassifier() {
	}

	/**
	 * @param title              공고명(003 notice_title). 없으면 빈 문자열로 본다
	 * @param procurementClasses 공공조달분류명(필드명 → 값). 원문이 없으면 빈 맵
	 */
	public static Result classify(String title, Map<String, String> procurementClasses) {
		Objects.requireNonNull(procurementClasses, "procurementClasses");
		String titleText = normalize(title);
		Map<String, String> classes = new LinkedHashMap<>();
		procurementClasses.forEach((field, value) -> {
			if (value != null && !value.isBlank()) {
				classes.put(field, normalize(value));
			}
		});
		String all = titleText + " " + String.join(" ", classes.values());
		boolean classIsIt = classes.values().stream().anyMatch(v -> containsAny(v, IT_PROCUREMENT_CLASS) != null);
		boolean strong = containsAny(all, STRONG_IT) != null || classIsIt;
		boolean itContext = strong || containsAny(all, WEAK_IT) != null;

		Map<String, Code> codes = new LinkedHashMap<>();
		for (Rule rule : RULES) {
			if (rule.needsItContext() && !strongExcept(all, rule) && !classIsIt) {
				continue;
			}
			List<String> matched = new ArrayList<>();
			for (String keyword : rule.keywords()) {
				if (contains(all, keyword)) {
					matched.add(keyword);
				}
			}
			if (matched.isEmpty()) {
				continue;
			}
			if (rule.groupOnly()) {
				boolean detailOfGroup = codes.values().stream().anyMatch(c -> rule.code().equals(c.parentCode()));
				if (!detailOfGroup) {
					codes.put(rule.code(), new Code(rule.code(), null, Level.GROUP_ONLY, List.copyOf(matched)));
				}
			} else {
				codes.remove(rule.parentCode());
				codes.put(rule.code(), new Code(rule.code(), rule.parentCode(), Level.DETAIL, List.copyOf(matched)));
			}
		}

		Set<String> usedFields = new LinkedHashSet<>();
		if (!titleText.isEmpty()) {
			usedFields.add(TITLE_FIELD);
		}
		usedFields.addAll(classes.keySet());
		ScopeStatus status;
		String reason;
		if (!codes.isEmpty()) {
			status = ScopeStatus.IN_SERVICE_SCOPE;
			List<String> parts = new ArrayList<>();
			codes.values().forEach(c -> parts.add(c.code() + "(" + String.join(",", c.matched()) + ")"));
			reason = "키워드 일치: " + String.join("; ", parts);
		} else if (strong) {
			status = ScopeStatus.IN_SERVICE_SCOPE;
			reason = classIsIt ? "공공조달분류가 정보화 분류이나 세부 분야 키워드 없음" : "정보화 용역 단어가 있으나 세부 분야 키워드 없음";
		} else if (itContext) {
			status = ScopeStatus.REVIEW_REQUIRED;
			reason = "시스템·플랫폼·데이터 등 경계 단어만 있음(검토 필요)";
		} else {
			status = ScopeStatus.OUT_OF_SERVICE_SCOPE;
			reason = "정보화·AI 관련 단어 없음";
		}
		return new Result(status, List.copyOf(codes.values()), reason, List.copyOf(usedFields));
	}

	/** 정보화 문맥이 필요한 규칙: 그 규칙 자신의 키워드를 빼고도 강한 단어가 있어야 한다(예: "유지관리"만으로는 부족). */
	private static boolean strongExcept(String text, Rule rule) {
		for (String word : STRONG_IT) {
			if (contains(text, word) && !rule.keywords().contains(word)) {
				return true;
			}
		}
		for (String word : WEAK_IT) {
			if (contains(text, word) && rule.keywords().stream().noneMatch(k -> k.contains(word))) {
				return true;
			}
		}
		return false;
	}

	private static String containsAny(String text, List<String> words) {
		for (String word : words) {
			if (contains(text, word)) {
				return word;
			}
		}
		return null;
	}

	/** 영문 키워드는 앞뒤가 영문자가 아닐 때만(예: "ai"가 "main"에 걸리지 않게). 한글은 부분 일치. */
	static boolean contains(String text, String keyword) {
		if (keyword.chars().allMatch(ch -> ch < 128)) {
			return Pattern.compile("(?<![a-z])" + Pattern.quote(keyword) + "(?![a-z])").matcher(text).find();
		}
		return text.contains(keyword);
	}

	private static String normalize(String value) {
		return value == null ? "" : value.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
	}

	private static Rule detail(String code, String parent, boolean needsItContext, String... keywords) {
		return new Rule(code, parent, false, needsItContext, List.of(keywords));
	}

	private static Rule group(String code, String... keywords) {
		return new Rule(code, null, true, false, List.of(keywords));
	}

	/** basis에 남기는 공고명 필드 이름. */
	public static final String TITLE_FIELD = "notice_title";

	private record Rule(String code, String parentCode, boolean groupOnly, boolean needsItContext, List<String> keywords) {
	}

	public enum ScopeStatus {
		IN_SERVICE_SCOPE,
		OUT_OF_SERVICE_SCOPE,
		REVIEW_REQUIRED
	}

	public enum Level {
		DETAIL,
		GROUP_ONLY
	}

	/**
	 * @param parentCode 세부면 그룹 코드, 그룹만이면 null
	 * @param matched    걸린 키워드(정규화된 형태)
	 */
	public record Code(String code, String parentCode, Level level, List<String> matched) {
	}

	/**
	 * @param usedFields 분류에 쓴 입력 필드(공고명·공공조달분류명)
	 */
	public record Result(ScopeStatus status, List<Code> codes, String reason, List<String> usedFields) {
	}
}
