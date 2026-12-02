package a509.sai42.analysis.eligibility;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import a509.sai42.analysis.eligibility.comparison.CertificationJudge;
import a509.sai42.analysis.eligibility.comparison.ComparisonCondition;
import a509.sai42.analysis.eligibility.comparison.ComparisonJudgment;
import a509.sai42.analysis.eligibility.comparison.PerformanceJudge;
import a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule;
import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.PerformanceRecord;
import tools.jackson.databind.JsonNode;

/**
 * 고정 010 자격 규칙 트리의 BE3 서버 판정(추출 승인 조립기 {@code ApprovedAssembler}의 판정 부분, 체크리스트 §3 ③-2).
 * 2단계 분류 모델은 자격을 판정하지 않고, 이 판정을 그대로 받아 계획에 싣는다(서버 판정 = 계획 판정).
 * <ul>
 *   <li>잎 조건(LOGICAL이 아닌 행)마다 010 {@code comparison}을 해석한다({@link ComparisonCondition}).
 *       <ul>
 *         <li>{@code INDUSTRY_LICENSE}·{@code REGION}·{@code SANCTION}: 010 비교기로 판정하지 않고 정형 제한 판정(112와 같은 값)을 쓴다
 *             (BE2 경계 합의·D3). 정형 판정이 없으면 원문 확인.</li>
 *         <li>{@code PERFORMANCE}: {@link PerformanceJudge}, {@code CERTIFICATION}·{@code COMPANY_SIZE}: {@link CertificationJudge}.</li>
 *         <li>비교 칸 없음(옛 행)·모르는 값·{@code OTHER}·형식 오류: 판정하지 않고 원문 확인({@link ComparisonJudgment#unsupported}).</li>
 *       </ul></li>
 *   <li>논리 묶음은 {@link EligibilityComposer}로 다시 조합한다(NOT 묶음은 해당 없음으로 둔다 — 저장·최종화와 같은 규칙).</li>
 * </ul>
 * 새 판정 규칙을 만들지 않는다: 잎 판정은 이미 합의된 판정기 그대로이고, 모르는 것은 모두 원문 확인으로 보낸다.
 */
public final class ServerEligibilityJudgments {

	static final Set<String> STRUCTURED_SUBJECTS = Set.of("INDUSTRY_LICENSE", "REGION", "SANCTION");

	/**
	 * 판정에 쓰는 고정 기업 값.
	 * @param structured 정형 제한 판정(업종·지역·제재). 없으면 null(그 조건은 원문 확인)
	 */
	public record Inputs(List<PerformanceRecord> performance, List<CertificationJudge.CompanyCertification> certifications, String companySize,
		boolean sizeMemberInput, NoticeDates dates, DataBasis basis, StructuredEligibilityService.Result structured,
		List<UUID> companySizeEvidence, Map<UUID, List<UUID>> itemEvidence) {
		/**
		 * @param companySizeEvidence 규모 항목의 056 근거 ID(규모 충족 판정의 근거, 11-13). 없으면 빈 목록
		 * @param itemEvidence        프로필 항목(050 item_id) → 056 근거 ID. 정형 제한(면허·지역·제재) 충족 판정이 쓴 항목의 근거를 찾는다
		 */
		public Inputs {
			performance = performance == null ? List.of() : List.copyOf(performance);
			certifications = certifications == null ? List.of() : List.copyOf(certifications);
			Objects.requireNonNull(basis);
			companySizeEvidence = companySizeEvidence == null ? List.of() : List.copyOf(companySizeEvidence);
			itemEvidence = itemEvidence == null ? Map.of() : Map.copyOf(itemEvidence);
		}

		/** 근거 ID 없는 이전 형식(시험·기존 호출). 충족 판정에 근거가 실리지 않는다. */
		public Inputs(List<PerformanceRecord> performance, List<CertificationJudge.CompanyCertification> certifications, String companySize,
			boolean sizeMemberInput, NoticeDates dates, DataBasis basis, StructuredEligibilityService.Result structured) {
			this(performance, certifications, companySize, sizeMemberInput, dates, basis, structured, List.of(), Map.of());
		}
	}

	/**
	 * 잎 조건 하나의 판정(102 판정 근거·보완 안내에 쓰는 값 포함).
	 * @param supportingEvidence 충족(SATISFIED) 판정을 실제로 뒷받침한 회사 근거(056 ID, 11-13). 충족이 아니면 비어 있다
	 */
	public record Leaf(JudgmentStatus status, String reasonCode, Map<String, String> detail, List<String> supplements, Set<UUID> supportingEvidence) {
		public Leaf {
			Objects.requireNonNull(status);
			Objects.requireNonNull(reasonCode);
			// 판정기 상세에는 값이 없는 칸(null)이 있다(예: 기간 지정 없는 실적의 windowStart). Map.copyOf는 null을 거절하므로 순서·null을 보존해 복사한다
			detail = detail == null ? Map.of() : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(detail));
			supplements = supplements == null ? List.of() : List.copyOf(supplements);
			supportingEvidence = supportingEvidence == null ? Set.of() : java.util.Collections.unmodifiableSet(new java.util.LinkedHashSet<>(supportingEvidence));
			if (status != JudgmentStatus.SATISFIED && !supportingEvidence.isEmpty()) throw new IllegalArgumentException("Evidence is only for a satisfied leaf");
		}

		public Leaf(JudgmentStatus status, String reasonCode, Map<String, String> detail, List<String> supplements) {
			this(status, reasonCode, detail, supplements, Set.of());
		}
	}

	/**
	 * @param outcome 트리 조합 결과(요약·모든 규칙 판정)
	 * @param leaves  잎 조건별 판정 근거
	 */
	public record Result(EligibilityComposer.Outcome outcome, Map<UUID, Leaf> leaves) {
		public Result { leaves = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(leaves)); }
		/** 계획·분류 요청에 싣는 서버 판정(잎 조건 + NOT 묶음 해당 없음). 논리 AND·OR 묶음은 저장 때 다시 조합한다. */
		public Map<UUID, JudgmentStatus> planJudgments(List<EligibilityRule> rules) {
			Map<UUID, JudgmentStatus> judgments = new LinkedHashMap<>();
			for (var rule : rules) {
				if (!logical(rule) || "NOT".equals(rule.logicalOperator())) judgments.put(rule.ruleId(), outcome.judgments().get(rule.ruleId()));
			}
			return judgments;
		}

		/**
		 * 충족 잎 조건 → 그 판정을 뒷받침한 회사 근거(056 ID). 근거가 없는 충족 잎은 들어가지 않는다(저장 단계가 보류한다, 11-13).
		 * 추출·분류 없이 계획을 만드는 경로(기준 0건)가 계획의 자격 근거로 봉인한다.
		 */
		public Map<UUID, Set<UUID>> supportingEvidence() {
			Map<UUID, Set<UUID>> evidence = new LinkedHashMap<>();
			leaves.forEach((rule, leaf) -> {
				if (leaf.status() == JudgmentStatus.SATISFIED && !leaf.supportingEvidence().isEmpty()) evidence.put(rule, leaf.supportingEvidence());
			});
			return evidence;
		}
	}

	private final PerformanceJudge performance = new PerformanceJudge();
	private final CertificationJudge certification = new CertificationJudge();
	private final EligibilityComposer composer = new EligibilityComposer();

	public Result judge(List<EligibilityRule> rules, Inputs inputs) {
		Objects.requireNonNull(rules);
		Objects.requireNonNull(inputs);
		Map<UUID, List<EligibilityRule>> children = new LinkedHashMap<>();
		Map<UUID, EligibilityRule> byId = new LinkedHashMap<>();
		for (var rule : rules) {
			if (byId.put(rule.ruleId(), rule) != null) throw new IllegalArgumentException("Duplicate eligibility rule " + rule.ruleId());
			children.computeIfAbsent(rule.parentRuleId(), k -> new ArrayList<>()).add(rule);
		}
		for (var rule : rules) {
			if (rule.parentRuleId() != null && !byId.containsKey(rule.parentRuleId())) {
				throw new IllegalArgumentException("Eligibility rule parent is outside the fixed tree: " + rule.ruleId());
			}
		}
		Map<UUID, Leaf> leaves = new LinkedHashMap<>();
		for (var rule : rules) if (!logical(rule)) leaves.put(rule.ruleId(), leaf(rule, inputs));
		List<EligibilityComposer.Node> groups = children.getOrDefault(null, List.of()).stream().map(r -> node(r, children, leaves, true)).toList();
		return new Result(composer.compose(groups), leaves);
	}

	Leaf leaf(EligibilityRule rule, Inputs inputs) {
		String subject = text(rule.comparison(), "subject");
		if (subject != null && STRUCTURED_SUBJECTS.contains(subject)) {
			var structured = inputs.structured();
			var judgment = structured == null ? null : switch (subject) {
				case "INDUSTRY_LICENSE" -> structured.industry();
				case "REGION" -> structured.region();
				default -> structured.sanction();
			};
			if (judgment == null) return from(ComparisonJudgment.unsupported("STRUCTURED_LIMIT_NOT_JUDGED:" + subject));
			Map<String, String> detail = new LinkedHashMap<>(judgment.detail());
			detail.put("structuredSubject", subject);
			return new Leaf(judgment.status(), judgment.reasonCode(), detail, List.of(),
				judgment.status() == JudgmentStatus.SATISFIED ? structuredEvidence(subject, structured, inputs.itemEvidence()) : Set.of());
		}
		var parsed = ComparisonCondition.parse(rule.comparison(), rule.requiredValue());
		if (!parsed.supported()) return from(ComparisonJudgment.unsupported(parsed.unsupported()));
		var condition = parsed.condition();
		var judged = switch (condition.subject()) {
			case PERFORMANCE -> performance.judge(condition, inputs.performance(), inputs.dates());
			case CERTIFICATION, COMPANY_SIZE -> certification.judge(condition, inputs.certifications(), inputs.companySize(),
				inputs.sizeMemberInput(), inputs.dates(), inputs.basis(), inputs.companySizeEvidence());
		};
		return from(judged);
	}

	/** 정형 제한 충족 판정이 쓴 프로필 항목(면허: 업종 코드, 지역: 본점·지점, 제재: 제재 상태)의 056 근거. 항목 추적이 없으면 비어 있다. */
	static Set<UUID> structuredEvidence(String subject, StructuredEligibilityService.Result structured, Map<UUID, List<UUID>> itemEvidence) {
		var inputs = structured.inputs();
		var used = inputs == null ? null : inputs.usedItems();
		if (used == null || used.isEmpty()) return Set.of();
		Set<String> fields = switch (subject) {
			case "INDUSTRY_LICENSE" -> Set.of(a509.sai42.company.api.ProfileFields.INDUSTRY_CODES);
			case "REGION" -> Set.of(a509.sai42.company.api.ProfileFields.HEADQUARTERS_REGION, a509.sai42.company.api.ProfileFields.BRANCH_REGIONS);
			default -> Set.of(a509.sai42.company.api.ProfileFields.SANCTION_STATUS);
		};
		Set<UUID> evidence = new java.util.LinkedHashSet<>();
		for (var item : used) {
			if (item.itemId() != null && fields.contains(item.field())) evidence.addAll(itemEvidence.getOrDefault(item.itemId(), List.of()));
		}
		return evidence;
	}

	/**
	 * 맨 위나 AND 묶음 바로 아래의 잎 중 비교 칸 자체가 없거나(AI가 비교 정보를 내지 않은 조건) 필수가 아닌(010 is_mandatory=false)
	 * 잎은 자격 합성에서 뺀다(해당 없음). 잎 판정 근거는 그대로 남고, 상세에는 원문 참고 조건으로 보인다.
	 * OR·UNKNOWN 아래에서는 빼지 않는다: 판정 못 하는 대안을 지우면 남은 대안 결과가 그대로 올라가 결론이 뒤집힌다.
	 * 하위가 모두 해당 없음인 묶음도 해당 없음이다(저장 재조합과 같은 규칙).
	 * 맨 위나 AND 아래의 OR 묶음은 하위 잎이 모두 비교 칸 없음일 때만 묶음째 뺀다(11-15). OR 안의 OR은 빼지 않는다.
	 * 공동수급 구성 조건({@link #consortiumOnly})도 맨 위나 AND 아래에서만 뺀다(11-15, BE2 ruleType).
	 *
	 * @param underAnd 맨 위이거나 부모가 AND 묶음이면 true
	 */
	private static EligibilityComposer.Node node(EligibilityRule rule, Map<UUID, List<EligibilityRule>> children, Map<UUID, Leaf> leaves,
		boolean underAnd) {
		if (!logical(rule)) {
			Leaf leaf = leaves.get(rule.ruleId());
			boolean excluded = underAnd && (comparisonMissing(leaf) || !rule.mandatory() || consortiumOnly(rule, leaf));
			return new EligibilityComposer.Node(rule.ruleId(), rule.mandatory(), excluded, null, excluded ? null : leaf.status(), List.of());
		}
		EligibilityComposer.Operator operator = operatorOf(rule);
		// 11-15: 맨 위나 AND 아래의 OR 묶음인데 하위 잎이 전부 비교 칸 없음이면 묶음째 뺀다. 판정할 대안이 하나도 없어 남은 대안으로
		// 결론이 뒤집힐 일이 없다(AND 아래 잎 하나를 빼는 것과 같음). 하위도 모두 해당 없음으로 두어 상세에 원문 참고로 보인다.
		if (underAnd && operator == EligibilityComposer.Operator.OR && allComparisonMissing(rule, children, leaves)) {
			return excluded(rule, children, operator);
		}
		boolean and = operator == EligibilityComposer.Operator.AND;
		var kids = children.getOrDefault(rule.ruleId(), List.of()).stream().map(r -> node(r, children, leaves, and)).toList();
		return new EligibilityComposer.Node(rule.ruleId(), rule.mandatory(),
			operator == EligibilityComposer.Operator.NOT || EligibilityComposer.Node.noApplicableChild(kids), operator, null, kids);
	}

	/** 공동수급 구성 조건의 010 {@code ruleType}(BE2 포트 원문 문자열). */
	public static final String CONSORTIUM_CONDITION = "CONSORTIUM_CONDITION";

	/**
	 * 11-15: 공동수급을 할 때의 구성 조건(예: 구성원 5개사 이하, 지분율 10% 이상)인데 판정할 비교 정보가 없는 잎인지.
	 * {@code ruleType}이 정확히 {@value #CONSORTIUM_CONDITION}이고 비교 칸이 없거나 주제가 정확히 {@code OTHER}일 때만이다.
	 * 단독 입찰 기준 분석에서는 판정 대상이 아니라 원문 참고로 둔다. 실적·인증처럼 비교할 수 있는 공동수급 조건은 지금처럼 판정한다.
	 * 공동수급 의무 조항은 참가 자격 유형(PARTICIPATION_ELIGIBILITY)으로 오므로 여기 걸리지 않는다. 8.2 사유 SQL({@code CONSORTIUM_ONLY})과 같은 기준.
	 */
	static boolean consortiumOnly(EligibilityRule rule, Leaf leaf) {
		if (!CONSORTIUM_CONDITION.equals(rule.ruleType())) return false;
		if (comparisonMissing(leaf)) return true;
		var subject = rule.comparison() == null ? null : rule.comparison().get("subject");
		return subject != null && subject.isString() && "OTHER".equals(subject.asString());
	}

	/** 하위가 있고, 하위 잎이 모두 비교 칸 없음인지(하위 묶음은 그 안의 잎까지 본다). */
	static boolean allComparisonMissing(EligibilityRule rule, Map<UUID, List<EligibilityRule>> children, Map<UUID, Leaf> leaves) {
		if (!logical(rule)) return comparisonMissing(leaves.get(rule.ruleId()));
		var kids = children.getOrDefault(rule.ruleId(), List.of());
		return !kids.isEmpty() && kids.stream().allMatch(kid -> allComparisonMissing(kid, children, leaves));
	}

	/** 이 규칙과 하위 전체를 해당 없음으로 둔 노드. */
	private static EligibilityComposer.Node excluded(EligibilityRule rule, Map<UUID, List<EligibilityRule>> children,
		EligibilityComposer.Operator operator) {
		var kids = children.getOrDefault(rule.ruleId(), List.of()).stream().map(kid -> excluded(kid, children, logical(kid)
			? operatorOf(kid) : null)).toList();
		return new EligibilityComposer.Node(rule.ruleId(), rule.mandatory(), true, operator, null, kids);
	}

	private static EligibilityComposer.Operator operatorOf(EligibilityRule rule) {
		try {
			return EligibilityComposer.Operator.valueOf(String.valueOf(rule.logicalOperator()));
		} catch (IllegalArgumentException e) {
			return EligibilityComposer.Operator.UNKNOWN;
		}
	}

	/** 비교 칸이 없어 판정하지 못한 잎인지. */
	static boolean comparisonMissing(Leaf leaf) {
		return ComparisonJudgment.UNSUPPORTED.equals(leaf.reasonCode())
			&& ComparisonCondition.COMPARISON_MISSING.equals(leaf.detail().get("unsupported"));
	}

	private static Leaf from(ComparisonJudgment judgment) {
		return new Leaf(judgment.status(), judgment.reasonCode(), judgment.detail(), judgment.supplements(), judgment.supportingEvidence());
	}

	static boolean logical(EligibilityRule rule) {
		return "LOGICAL".equals(rule.kind());
	}

	private static String text(JsonNode node, String field) {
		if (node == null) return null;
		JsonNode value = node.get(field);
		return value != null && value.isString() && !value.asString().isBlank() ? value.asString() : null;
	}
}
