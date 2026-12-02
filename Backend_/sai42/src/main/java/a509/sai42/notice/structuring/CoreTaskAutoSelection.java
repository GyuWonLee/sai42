package a509.sai42.notice.structuring;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.structuring.NoticeAdoptionService.TaskItem;

/**
 * 핵심 과업 임시 자동 선택(S3)과 균등 가중치(S4) — 검수 담당·화면이 생기기 전까지 쓰는 규칙(BE3 11-10 회신).
 *
 * <ul>
 *   <li><b>규칙 {@value #POLICY_VERSION}</b>: 봉인된 R의 011 중 TASK 항목 하나가 과업 키 하나다(ADOPTED). 제목·설명이 공백 정규화 뒤
 *       완전히 같은 TASK 항목은 먼저 나온 항목으로 합친다(MERGED). 균등 가중치라 같은 과업이 두 번 들어가면 두 배로 반영되기 때문이다.
	 *       DELIVERABLE와 서약서 서두로 확인되는 서식은 핵심 과업으로 채택하지 않는다. 원래 011과 근거는 보존하고 S3에 제외 사유를 남긴다.</li>
 *   <li><b>만들지 않는 경우</b>({@link Status}): TASK 항목이 0개면 {@code NO_TASK_ITEMS} — "핵심 과업 없음" 확정(EMPTY_CONFIRMED)을
 *       자동으로 만들지 않고 대기로 둔다. 채택할 과업(합쳐진 항목 포함) 중 근거(013 DIRECT·EQUIVALENT)가 0건인 것이 있으면
 *       {@code TASK_EVIDENCE_EMPTY} — BE3가 유료 호출 전에 보류할 묶음을 만들지 않는다.</li>
 *   <li><b>단일 R 규칙</b>: 넘긴 S2가 TASK 영역으로 채택한 R이 정확히 하나이고 그것이 넘긴 R일 때만 만든다. 아니면
 *       {@code TASK_SCOPE_MISMATCH}. 과업 키가 R 안의 item_id라서 여러 R을 한 선택에 담으면 키가 겹칠 수 있다.</li>
 *   <li>과업 키는 {@code auto/<011 item_id>}다. 정책 버전을 S3에 남겨, 나중에 검수 확정으로 바꿀 때 임시 규칙으로 채택한 묶음을 구분한다.
 *       검수 확정은 이 선택을 고치지 않고 새 S3·새 묶음을 채택한다(포인터 세대 증가).</li>
 *   <li><b>최소 검사 {@value #POLICY_VERSION_MIN_CHECK}</b>(스위치 {@code sai42.notice.structuring.core-task-min-check.enabled},
 *       기본 꺼짐): AI가 서식·서명란 조각을 과업으로 냈을 때 핵심 과업으로 채택하지 않는다. 본문(없으면 제목)의 글자·숫자가
 *       {@value #MIN_CONTENT_CHARS}자 미만이면 {@value #REASON_TOO_SHORT}, 별지·서식 머리, 서명·날인란, 빈 날짜 칸, "귀하"로 끝나는
 *       제출 서식이면 {@value #REASON_FORM_PATTERN}로 제외한다. 다른 제외와 같이 011과 근거는 보존하고 S3에 사유만 남긴다.
 *       중복 합치기도 제목을 빼고 본문(공백 정규화)만 비교한다(제목만 다르게 잘린 같은 글을 MERGED로 합치고 근거는 모은다).
 *       다만 본문의 글자·숫자가 {@value #MIN_MERGE_BODY_CHARS}자 미만이면("과업지시서 참조" 같은 뻔한 문구) 제목까지 같이 비교한다(AI 11-16 리뷰).
 *       모두 제외되면 {@code NO_TASK_ITEMS}로 보류된다. 꺼져 있으면 v2와 결과·증명이 같다.</li>
 *   <li>S3·S4까지만 만든다. S2·묶음·채택은 호출자(구조화 실행기) 몫이다.</li>
 * </ul>
 */
@Service
public class CoreTaskAutoSelection {

	public static final String POLICY_VERSION = "core-task-auto/v2";
	public static final String REASON_DELIVERABLE = "AUTO_RULE_DELIVERABLE_NOT_TASK";
	public static final String REASON_DECLARATION_FORM = "AUTO_RULE_DECLARATION_FORM_NOT_CORE_TASK";
	/** 최소 검사를 켰을 때의 규칙 버전. 꺼져 있으면 {@link #POLICY_VERSION} */
	public static final String POLICY_VERSION_MIN_CHECK = "core-task-auto/v3";
	public static final String REASON_TOO_SHORT = "AUTO_RULE_TOO_SHORT_NOT_CORE_TASK";
	public static final String REASON_FORM_PATTERN = "AUTO_RULE_FORM_PATTERN_NOT_CORE_TASK";
	/** 이보다 글자·숫자가 적은 본문은 과업 내용으로 보지 않는다(예: "서명", "(인)", "가.") */
	static final int MIN_CONTENT_CHARS = 6;
	/** 본문만으로 합치려면 본문 글자·숫자가 이만큼은 있어야 한다. 더 짧으면 제목까지 같이 비교한다(뻔한 문구로 다른 과업이 합쳐지지 않게) */
	static final int MIN_MERGE_BODY_CHARS = 12;
	static final String KEY_PREFIX = "auto/";

	public enum Status {
		/** S3·S4를 만들었다(또는 같은 내용이 이미 있어 재사용) */
		SELECTED,
		/** TASK 항목이 없다. 자동으로 "핵심 과업 없음"을 확정하지 않는다 */
		NO_TASK_ITEMS,
		/** 채택할 과업 중 근거가 0건인 것이 있다 */
		TASK_EVIDENCE_EMPTY,
		/** 넘긴 S2가 이 R 하나만을 TASK 영역으로 채택한 것이 아니다(S2 없음·다른 버전·TASK 미채택·다른 R·R 여러 개) */
		TASK_SCOPE_MISMATCH
	}

	/**
	 * @param taskSelectionId SELECTED일 때만 S3 id
	 * @param weightPackageId SELECTED일 때만 S4 id
	 * @param coreTaskCount   채택한 과업 키 수
	 * @param mergedCount     같은 문구라 합친 TASK 항목 수
	 * @param excludedCount   채택하지 않은 산출물·서약 서식 항목 수
	 */
	public record Result(Status status, UUID taskSelectionId, UUID weightPackageId, int coreTaskCount, int mergedCount,
						 int excludedCount) {

		public boolean selected() {
			return status == Status.SELECTED;
		}
	}

	private record Row(UUID id, String itemId, String type, String title, String description, boolean hasEvidence) {
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeAdoptionService adoption;
	private final boolean minCheck;

	public CoreTaskAutoSelection(NamedParameterJdbcTemplate jdbc, NoticeAdoptionService adoption) {
		this(jdbc, adoption, false);
	}

	@Autowired
	public CoreTaskAutoSelection(NamedParameterJdbcTemplate jdbc, NoticeAdoptionService adoption,
		@Value("${sai42.notice.structuring.core-task-min-check.enabled:false}") boolean minCheck) {
		this.jdbc = jdbc;
		this.adoption = adoption;
		this.minCheck = minCheck;
	}

	/**
	 * @param revisionId       공고 확정 버전(003)
	 * @param reviewSnapshotId 이 R을 TASK 영역으로 채택한 검토 스냅숏(S2)
	 * @param resultSetId      봉인된 R
	 */
	@Transactional
	public Result select(UUID revisionId, UUID reviewSnapshotId, UUID resultSetId) {
		// 단일 R 규칙: 이 S2가 TASK 영역으로 채택한 R이 정확히 하나이고 그것이 넘긴 R일 때만 진행한다(BE3 리뷰).
		// S2가 채택하지 않은 R로 S3를 만들면 BE3 최종화가 RESULT_SET_MISMATCH로 막고, R이 여럿이면 일부 과업만 선택된다.
		List<UUID> adoptedForTask = jdbc.queryForList("""
			SELECT DISTINCT raa.result_set_id
			FROM notice_review_area_adoption raa
			JOIN notice_review_snapshot s ON s.id = raa.review_snapshot_id
			WHERE s.id = :review AND s.opportunity_revision_id = :rev AND raa.area = 'TASK'
			""", new MapSqlParameterSource("review", reviewSnapshotId).addValue("rev", revisionId), UUID.class);
		if (adoptedForTask.size() != 1 || !adoptedForTask.getFirst().equals(resultSetId)) {
			return new Result(Status.TASK_SCOPE_MISMATCH, null, null, 0, 0, 0);
		}
		List<Row> rows = jdbc.query("""
			SELECT q.id, q.item_id, q.requirement_type, q.title, q.description,
			       EXISTS (SELECT 1 FROM entity_evidence e
			               WHERE e.result_set_id = q.result_set_id AND e.entity_type = 'REQUIREMENT' AND e.entity_id = q.id
			                 AND e.link_role IN ('DIRECT', 'EQUIVALENT')) AS has_evidence
			FROM requirement q
			WHERE q.result_set_id = :set AND q.opportunity_revision_id = :rev
			ORDER BY q.requirement_order, q.item_id
			""", new MapSqlParameterSource("set", resultSetId).addValue("rev", revisionId), (rs, n) -> new Row(
			rs.getObject("id", UUID.class), rs.getString("item_id"), rs.getString("requirement_type"), rs.getString("title"),
			rs.getString("description"), rs.getBoolean("has_evidence")));

		Map<String, String> keyByText = new LinkedHashMap<>();
		Set<String> keysWithEvidence = new HashSet<>();
		List<TaskItem> items = new ArrayList<>();
		int merged = 0;
		int excluded = 0;
		int excludedDeclarations = 0;
		int excludedTooShort = 0;
		int excludedFormPatterns = 0;
		for (Row row : rows) {
			if (!"TASK".equals(row.type())) {
				items.add(new TaskItem(row.id(), resultSetId, "EXCLUDED", null, null, REASON_DELIVERABLE, List.of()));
				excluded++;
				continue;
			}
			if (declarationForm(row.title(), row.description())) {
				items.add(new TaskItem(row.id(), resultSetId, "EXCLUDED", null, null, REASON_DECLARATION_FORM, List.of()));
				excluded++;
				excludedDeclarations++;
				continue;
			}
			if (minCheck && tooShort(row.title(), row.description())) {
				items.add(new TaskItem(row.id(), resultSetId, "EXCLUDED", null, null, REASON_TOO_SHORT, List.of()));
				excluded++;
				excludedTooShort++;
				continue;
			}
			if (minCheck && formPattern(row.title(), row.description())) {
				items.add(new TaskItem(row.id(), resultSetId, "EXCLUDED", null, null, REASON_FORM_PATTERN, List.of()));
				excluded++;
				excludedFormPatterns++;
				continue;
			}
			// 최소 검사: 표시 제목은 조각마다 다르게 잘리므로 본문이 같으면 같은 과업으로 합친다(AI 11-16, 한림 142개 중 34개 중복)
			String text = minCheck ? mergeKey(row.title(), row.description())
				: normalize(row.title()) + "\n" + normalize(row.description());
			String existing = keyByText.get(text);
			String key = existing == null ? KEY_PREFIX + row.itemId() : existing;
			if (existing == null) {
				keyByText.put(text, key);
				items.add(new TaskItem(row.id(), resultSetId, "ADOPTED", key, null, null, List.of()));
			} else {
				items.add(new TaskItem(row.id(), resultSetId, "MERGED", null, key, null, List.of()));
				merged++;
			}
			if (row.hasEvidence()) {
				keysWithEvidence.add(key);
			}
		}
		int coreTasks = keyByText.size();
		if (coreTasks == 0) {
			return new Result(Status.NO_TASK_ITEMS, null, null, 0, 0, excluded);
		}
		if (!keysWithEvidence.containsAll(keyByText.values())) {
			return new Result(Status.TASK_EVIDENCE_EMPTY, null, null, coreTasks, merged, excluded);
		}
		Map<String, Object> proof = new LinkedHashMap<>();
		String policy = minCheck ? POLICY_VERSION_MIN_CHECK : POLICY_VERSION;
		proof.put("rule", policy);
		proof.put("resultSetId", resultSetId.toString());
		proof.put("coreTaskCount", coreTasks);
		proof.put("mergedCount", merged);
		proof.put("excludedDeliverableCount", excluded - excludedDeclarations - excludedTooShort - excludedFormPatterns);
		proof.put("excludedDeclarationFormCount", excludedDeclarations);
		if (minCheck) {
			proof.put("excludedTooShortCount", excludedTooShort);
			proof.put("excludedFormPatternCount", excludedFormPatterns);
		}
		UUID selection = adoption.coreTaskSelection(revisionId, reviewSnapshotId, policy, items, 0, proof);
		Optional<UUID> weights = adoption.equalWeightPackage(revisionId, selection);
		return new Result(Status.SELECTED, selection, weights.orElseThrow(), coreTasks, merged, excluded);
	}

	/**
	 * 공백만 정규화: 유니코드 공백(줄바꿈 방지 공백 U+00A0, 전각 공백 U+3000 등 구분자 전체)까지 일반 공백 하나로 바꾸고 앞뒤를 뗀다.
	 * 다른 글자는 바꾸지 않는다(BE3 리뷰).
	 */
	static String normalize(String text) {
		return text == null ? "" : text.replaceAll("[\\s\\p{Z}]+", " ").strip();
	}

	/**
	 * 서약 양식의 명시적 서두만 구분한다. 기술적 보안 의무나 서약서 관리 기능을 일반 키워드로 제외하지 않는다.
	 * 표시 제목은 잘릴 수 있으므로 전체 본문이 있을 때는 본문만 검사한다. 본문 중간의 인용은 대상이 아니다.
	 */
	static boolean declarationForm(String title, String description) {
		String text = normalize(description == null || description.isBlank() ? title : description);
		return text.startsWith("위 청렴계약 서약은 상호신뢰를 바탕으로 한 약속으로서")
			|| text.matches("^본인은 [『「‘\"].{1,240}?[』」’\"]의? 관련 업무를 수행함에 있어 다음 ?사항을 준수할 것을 서약합니다[.。]?(?: .*|$)");
	}

	/** 검사 대상 본문: 전체 본문이 있으면 본문, 없으면 제목(표시 제목은 잘릴 수 있다). */
	private static String body(String title, String description) {
		return normalize(description == null || description.isBlank() ? title : description);
	}

	/** 최소 검사의 중복 비교 키: 본문이 충분히 길면 본문만, 짧으면 제목과 본문. */
	static String mergeKey(String title, String description) {
		String body = body(title, description);
		return letterOrDigitCount(body) >= MIN_MERGE_BODY_CHARS ? body : normalize(title) + "\n" + body;
	}

	private static long letterOrDigitCount(String text) {
		return text.codePoints().filter(Character::isLetterOrDigit).count();
	}

	/** 글자·숫자(한글·영문·숫자 등)가 {@value #MIN_CONTENT_CHARS}자 미만이면 과업 내용으로 보지 않는다. */
	static boolean tooShort(String title, String description) {
		return letterOrDigitCount(body(title, description)) < MIN_CONTENT_CHARS;
	}

	/** 괄호로 둘러싼 서식·별지 머리: "[별지 제3호 서식]", "<서식 1>", "【별표 2】" */
	private static final Pattern FORM_HEAD = Pattern.compile(
		"^[\\[［<〈《(（【]\\s*(?:(?:별지|별표|붙임|첨부)\\s*)?(?:제\\s*\\d+\\s*호\\s*)?(?:서식|별지|별표)");
	/**
	 * 괄호 없는 별지 머리: "별지 제3호 서식", "별표 2"처럼 머리 뒤에 "서식"이 오거나 머리만 있을 때만.
	 * "별표 2에 따른 장비 구축"처럼 문장이 이어지면 과업으로 둔다(AI 11-16 리뷰).
	 */
	private static final Pattern ANNEX_HEAD = Pattern.compile("^(?:별지|별표)\\s*(?:제\\s*)?\\d+\\s*(?:호\\s*)?(?:서식|$)");
	/**
	 * 서명·날인란: "(인)", "(서명)", "(서명 또는 인)", "(직인)". 숫자 뒤의 "(인)"("투입 인력 3(인)", "3 (인)")은 사람 수라 제외한다.
	 * 숫자와 괄호 사이 공백 3칸까지 같이 본다(AI 11-16 리뷰).
	 */
	private static final Pattern SIGNATURE = Pattern.compile(
		"(?<![0-9][ \\t]{0,3})[(（]\\s*(?:인|서명|직인|날인|서명\\s*또는\\s*(?:인|날인))\\s*[)）]");
	/** 빈 날짜 칸: "년 월 일"(공백 정규화 뒤, 숫자 없이 띄어 쓴 것), "2026. . ." */
	private static final Pattern BLANK_DATE = Pattern.compile("년 월 일|\\d{4}\\s*\\.\\s+\\.\\s+\\.");
	/** 제출처 받는 말로 끝나는 서식: "○○기관장 귀하" */
	private static final Pattern ADDRESSEE_END = Pattern.compile("(?:귀하|귀중)\\s*[.。]?$");

	/**
	 * 제출 서식 조각인지: 서식·별지 머리로 시작하거나, 서명·날인란·빈 날짜 칸이 있거나, "귀하"·"귀중"으로 끝난다.
	 * 과업 문장 중간의 "서식", "서명" 같은 일반 낱말(예: "서식 관리 기능을 개발한다")은 대상이 아니다.
	 */
	static boolean formPattern(String title, String description) {
		String text = body(title, description);
		return FORM_HEAD.matcher(text).find() || ANNEX_HEAD.matcher(text).find() || SIGNATURE.matcher(text).find()
			|| BLANK_DATE.matcher(text).find() || ADDRESSEE_END.matcher(text).find();
	}
}
