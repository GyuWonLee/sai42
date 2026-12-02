package a509.sai42.analysis.eligibility;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.analysis.eligibility.comparison.CertificationJudge;
import a509.sai42.analysis.eligibility.comparison.ComparisonCondition;
import a509.sai42.analysis.input.NoticeFixedInputSource.EligibilityRule;
import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;
import a509.sai42.common.domain.DataBasis;
import tools.jackson.databind.json.JsonMapper;

/**
 * 추출 승인 조립기의 서버 판정 부분(§3 ③-2). 잎 판정은 이미 합의된 판정기 그대로여야 하고(새 규칙 없음), 모르는 조건은 원문 확인,
 * 면허·지역·제재는 정형 제한 판정을 쓴다. 트리는 저장·최종화와 같은 조합 규칙(NOT 묶음 해당 없음)으로 다시 조합한다.
 */
class ServerEligibilityJudgmentsTest {

	static final JsonMapper JSON = new JsonMapper();
	final NoticeDates dates = new NoticeDates(Instant.parse("2026-11-01T00:00:00Z"), Instant.parse("2026-11-01T00:00:00Z"),
		Instant.parse("2026-11-20T06:00:00Z"), Instant.parse("2026-11-25T01:00:00Z"));
	final UUID root = UUID.randomUUID(), size = UUID.randomUUID(), legacy = UUID.randomUUID(), region = UUID.randomUUID(),
		notGroup = UUID.randomUUID(), underNot = UUID.randomUUID();

	EligibilityRule leaf(UUID id, UUID parent, String comparison, String requiredValue) {
		return leaf(id, parent, comparison, requiredValue, true);
	}

	EligibilityRule leaf(UUID id, UUID parent, String comparison, String requiredValue, boolean mandatory) {
		return new EligibilityRule(id, parent, "CONDITION", null, mandatory, "조건", "PARTICIPATING_COMPANY",
			comparison == null ? null : JSON.readTree(comparison), requiredValue == null ? null : JSON.readTree(requiredValue), "postprocess/v2", "p");
	}

	EligibilityRule group(UUID id, UUID parent, String operator) {
		return new EligibilityRule(id, parent, "LOGICAL", operator, true, "묶음", "PARTICIPATING_COMPANY");
	}

	List<EligibilityRule> tree() {
		return List.of(group(root, null, "AND"),
			leaf(size, root, "{\"subject\":\"COMPANY_SIZE\",\"operator\":\"EXISTS\",\"targetCode\":\"SMALL_MEDIUM\",\"referenceBasis\":\"NOT_SPECIFIED\"}", null),
			leaf(legacy, root, null, null),
			leaf(region, root, "{\"subject\":\"REGION\",\"operator\":\"EQ\"}", null),
			group(notGroup, root, "NOT"),
			leaf(underNot, notGroup, "{\"subject\":\"OTHER\",\"operator\":\"EQ\"}", null));
	}

	ServerEligibilityJudgments.Inputs inputs(StructuredEligibilityService.Result structured) {
		return new ServerEligibilityJudgments.Inputs(List.of(), List.of(), "LARGE", false, dates, DataBasis.PUBLIC_ONLY, structured);
	}

	@Test
	void 잎_판정은_합의된_판정기_그대로이고_모르는_조건은_원문_확인이다() {
		var result = new ServerEligibilityJudgments().judge(tree(), inputs(null));
		// 규모: CertificationJudge가 직접 낸 값과 같다(새 규칙 없음)
		var parsed = ComparisonCondition.parse(JSON.readTree("{\"subject\":\"COMPANY_SIZE\",\"operator\":\"EXISTS\",\"targetCode\":\"SMALL_MEDIUM\",\"referenceBasis\":\"NOT_SPECIFIED\"}"), null);
		assertThat(parsed.supported()).as(parsed.unsupported()).isTrue();
		var expected = new CertificationJudge().judge(parsed.condition(), List.of(), "LARGE", false, dates, DataBasis.PUBLIC_ONLY);
		assertThat(result.leaves().get(size).status()).isEqualTo(expected.status());
		assertThat(result.leaves().get(size).reasonCode()).isEqualTo(expected.reasonCode());
		// 비교 칸 없는 옛 행·OTHER는 원문 확인
		assertThat(result.leaves().get(legacy).status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(result.leaves().get(underNot).status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		// 지역은 정형 판정이 없으면 원문 확인(010 비교기로 판정하지 않음)
		assertThat(result.leaves().get(region).status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(result.leaves().get(region).detail()).containsEntry("unsupported", "STRUCTURED_LIMIT_NOT_JUDGED:REGION");
		// 모든 규칙이 판정을 갖고, 계획 판정은 잎 + NOT 묶음만
		assertThat(result.outcome().judgments()).containsKeys(root, size, legacy, region, notGroup, underNot);
		assertThat(result.planJudgments(tree())).containsOnlyKeys(size, legacy, region, notGroup, underNot);
	}

	@Test
	void 면허_지역_제재는_정형_제한_판정을_그대로_쓴다() {
		var restricted = new StructuredEligibilityJudge.Judgment(JudgmentStatus.PARTICIPATION_RESTRICTED, "REGION_NOT_ALLOWED",
			StructuredEligibilityJudge.Basis.PUBLIC);
		var satisfied = new StructuredEligibilityJudge.Judgment(JudgmentStatus.SATISFIED, "NO_SANCTION", StructuredEligibilityJudge.Basis.PUBLIC);
		var structured = new StructuredEligibilityService.Result(null, restricted, satisfied, null, mock(ProfileEligibilityInputs.class));
		var result = new ServerEligibilityJudgments().judge(tree(), inputs(structured));
		assertThat(result.leaves().get(region).status()).isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		assertThat(result.leaves().get(region).reasonCode()).isEqualTo("REGION_NOT_ALLOWED");
		assertThat(result.leaves().get(region).detail()).containsEntry("structuredSubject", "REGION");
		// 필수 AND 아래 참가 제한 잎이 있으면 요약은 조합기 규칙대로 참가 제한
		assertThat(result.outcome().summary()).isEqualTo(new EligibilityComposer().compose(List.of(
			new EligibilityComposer.Node(root, true, false, EligibilityComposer.Operator.AND, null, List.of(
				new EligibilityComposer.Node(size, true, false, null, result.leaves().get(size).status(), List.of()),
				new EligibilityComposer.Node(legacy, true, true, null, null, List.of()),
				new EligibilityComposer.Node(region, true, false, null, JudgmentStatus.PARTICIPATION_RESTRICTED, List.of()),
				new EligibilityComposer.Node(notGroup, true, true, EligibilityComposer.Operator.NOT, null, List.of(
					new EligibilityComposer.Node(underNot, true, false, null, JudgmentStatus.SOURCE_REVIEW_REQUIRED, List.of()))))))).summary());
	}

	/** 11-13: 충족 잎은 판정기가 실제로 센 실적·인증·규모 항목의 056 근거를 싣는다(추출·분류 없는 계획의 자격 근거). 충족이 아닌 잎은 비어 있다. */
	@Test
	void 충족_잎은_판정기가_실제로_센_실적_인증_규모_항목의_근거를_싣는다() {
		UUID perf = UUID.randomUUID(), cert = UUID.randomUUID();
		UUID recordEvidence = UUID.randomUUID(), excludedEvidence = UUID.randomUUID(), certEvidence = UUID.randomUUID(), sizeEvidence = UUID.randomUUID();
		String performance = "{\"subject\":\"PERFORMANCE\",\"operator\":\"GTE\",\"unit\":\"COUNT\",\"referenceBasis\":\"NOTICE_DATE\",\"lookback\":null,"
			+ "\"performanceDateBasis\":\"COMPLETION\",\"jointPerformance\":\"ALLOWED\"}";
		var rules = List.of(group(root, null, "AND"),
			leaf(perf, root, performance, "1"),
			leaf(cert, root, "{\"subject\":\"CERTIFICATION\",\"operator\":\"EXISTS\",\"targetCode\":\"ISO_27001\",\"referenceBasis\":\"NOT_SPECIFIED\"}", null),
			leaf(size, root, "{\"subject\":\"COMPANY_SIZE\",\"operator\":\"EXISTS\",\"targetCode\":\"SMALL_MEDIUM\",\"referenceBasis\":\"NOT_SPECIFIED\"}", null));
		var counted = record(java.time.LocalDate.of(2026, 10, 1), List.of(recordEvidence));
		var excluded = record(java.time.LocalDate.of(2026, 11, 30), List.of(excludedEvidence)); // 기준일 뒤 완료 → 제외
		var certification = new CertificationJudge.CompanyCertification("ISO_27001", java.time.LocalDate.of(2025, 1, 1), null,
			java.time.LocalDate.of(2027, 12, 31), false, false, List.of(certEvidence));
		var inputs = new ServerEligibilityJudgments.Inputs(List.of(counted, excluded), List.of(certification), "SMALL", false, dates,
			DataBasis.COMPANY_SHARED, null, List.of(sizeEvidence), java.util.Map.of());

		var result = new ServerEligibilityJudgments().judge(rules, inputs);

		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(result.leaves().get(perf).supportingEvidence()).as("확정 인정 실적의 근거만").containsExactly(recordEvidence);
		assertThat(result.leaves().get(cert).supportingEvidence()).containsExactly(certEvidence);
		assertThat(result.leaves().get(size).supportingEvidence()).containsExactly(sizeEvidence);
		assertThat(result.supportingEvidence()).containsOnlyKeys(perf, cert, size);
		// 규모 근거 칸이 없는 이전 형식 입력이면 실적·인증 근거(레코드 자체가 가진 값)만 남고, 충족이 아닌 잎에는 근거가 붙지 않는다
		var legacy = new ServerEligibilityJudgments().judge(rules, new ServerEligibilityJudgments.Inputs(List.of(counted), List.of(certification), "LARGE", false,
			dates, DataBasis.COMPANY_SHARED, null));
		assertThat(legacy.supportingEvidence()).containsOnlyKeys(perf, cert);
		assertThat(legacy.leaves().get(size).status()).isNotEqualTo(JudgmentStatus.SATISFIED);
		assertThat(legacy.leaves().get(size).supportingEvidence()).isEmpty();
	}

	static a509.sai42.company.api.PerformanceRecord record(java.time.LocalDate completed, List<UUID> evidence) {
		return new a509.sai42.company.api.PerformanceRecord(UUID.randomUUID(), a509.sai42.company.api.PerformanceRecord.PerformanceType.PROCUREMENT_CONTRACT,
			"사업", "기관", 100_000_000L, "KRW", null, null, "USER_SUPPLEMENT", "VERIFIED", a509.sai42.company.api.PerformanceRecord.PartyRole.SOLE, null,
			a509.sai42.company.api.PerformanceRecord.AmountScope.COMPANY_SHARE, a509.sai42.company.api.PerformanceRecord.AmountBasis.SOURCE_STATED,
			"USER_SUPPLEMENT", Instant.parse("2026-11-01T00:00:00Z"), evidence, null, null, null, null, null,
			a509.sai42.company.api.PerformanceRecord.CompletionStatus.COMPLETED, completed, null, null);
	}

	// 11-15: 비교 칸 자체가 없는 잎은 판정 근거가 없어 자격 합성에서 뺀다(해당 없음). 잎 판정 근거는 원문 확인 그대로 남는다

	static final String SMALL_MEDIUM = "{\"subject\":\"COMPANY_SIZE\",\"operator\":\"EXISTS\",\"targetCode\":\"SMALL_MEDIUM\",\"referenceBasis\":\"NOT_SPECIFIED\"}";

	ServerEligibilityJudgments.Inputs smallCompany() {
		return new ServerEligibilityJudgments.Inputs(List.of(), List.of(), "SMALL", false, dates, DataBasis.COMPANY_SHARED, null,
			List.of(UUID.randomUUID()), java.util.Map.of());
	}

	@Test
	void 비교_정보가_없는_잎은_자격_합성에서_빠지고_판정_가능한_조건으로_요약한다() {
		var rules = List.of(group(root, null, "AND"), leaf(size, root, SMALL_MEDIUM, null), leaf(legacy, root, null, null));

		var result = new ServerEligibilityJudgments().judge(rules, smallCompany());

		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(result.outcome().needsSourceReview()).isFalse();
		assertThat(result.outcome().judgments()).containsEntry(legacy, null).containsEntry(root, JudgmentStatus.SATISFIED);
		assertThat(result.planJudgments(rules)).containsEntry(legacy, null);
		// 잎 판정 근거는 그대로(원문 확인, 비교 칸 없음)
		assertThat(result.leaves().get(legacy).status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(ServerEligibilityJudgments.comparisonMissing(result.leaves().get(legacy))).isTrue();
	}

	@Test
	void 하위가_모두_비교_정보_없음인_묶음은_묶음도_해당_없음이다() {
		UUID inner = UUID.randomUUID(), other = UUID.randomUUID();
		var rules = List.of(group(root, null, "AND"), leaf(size, root, SMALL_MEDIUM, null),
			group(inner, root, "AND"), leaf(legacy, inner, null, null), leaf(other, inner, null, null));

		var result = new ServerEligibilityJudgments().judge(rules, smallCompany());

		assertThat(result.outcome().judgments()).containsEntry(inner, null).containsEntry(legacy, null).containsEntry(other, null);
		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SATISFIED);
	}

	/** OR·UNKNOWN 아래의 비교 정보 없는 잎을 빼면 판정 못 하는 대안이 사라져 남은 대안 결과(참가 제한)가 그대로 올라간다. */
	@Test
	void OR_UNKNOWN_아래의_비교_정보_없는_잎은_빼지_않고_원문_확인으로_남긴다() {
		UUID alternatives = UUID.randomUUID();
		var large = new ServerEligibilityJudgments.Inputs(List.of(), List.of(), "LARGE", false, dates, DataBasis.PUBLIC_ONLY, null);
		for (String operator : List.of("OR", "UNKNOWN")) {
			var rules = List.of(group(root, null, "AND"), group(alternatives, root, operator),
				leaf(legacy, alternatives, null, null), leaf(size, alternatives, SMALL_MEDIUM, null));

			var result = new ServerEligibilityJudgments().judge(rules, large);

			assertThat(result.outcome().judgments()).as(operator).containsEntry(legacy, JudgmentStatus.SOURCE_REVIEW_REQUIRED);
			assertThat(result.outcome().summary()).as(operator + ": 참가 제한으로 뒤집히지 않는다")
				.isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		}
	}

	/** AND 아래의 필수가 아닌 잎(010 is_mandatory=false)도 자격 합성에서 뺀다. OR 아래에서는 빼지 않는다. */
	@Test
	void AND_아래의_필수가_아닌_잎은_자격_합성에서_빠진다() {
		UUID optional = UUID.randomUUID(), alternatives = UUID.randomUUID(), optionalAlternative = UUID.randomUUID();
		var other = "{\"subject\":\"OTHER\",\"operator\":\"EQ\"}";
		var rules = List.of(group(root, null, "AND"), leaf(size, root, SMALL_MEDIUM, null), leaf(optional, root, other, null, false),
			group(alternatives, root, "OR"), leaf(region, alternatives, SMALL_MEDIUM, null), leaf(optionalAlternative, alternatives, other, null, false));

		var result = new ServerEligibilityJudgments().judge(rules, smallCompany());

		assertThat(result.outcome().judgments()).containsEntry(optional, null)
			.containsEntry(optionalAlternative, JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SATISFIED);
	}

	@Test
	void 필수_조건이_모두_비교_정보_없음이면_지금처럼_원문_확인이다() {
		var rules = List.of(group(root, null, "AND"), leaf(legacy, root, null, null));

		var result = new ServerEligibilityJudgments().judge(rules, smallCompany());

		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(result.outcome().judgments()).containsEntry(root, null).containsEntry(legacy, null);
	}

	/** 11-15: AND 아래 OR 묶음의 하위 잎이 모두 비교 정보 없음이면 묶음째 해당 없음이다. 하위 묶음 안의 잎까지 본다. */
	@Test
	void AND_아래_하위가_모두_비교_정보_없음인_OR_묶음은_묶음째_해당_없음이다() {
		UUID alternatives = UUID.randomUUID(), other = UUID.randomUUID(), inner = UUID.randomUUID(), deep = UUID.randomUUID();
		var rules = List.of(group(root, null, "AND"), leaf(size, root, SMALL_MEDIUM, null), group(alternatives, root, "OR"),
			leaf(legacy, alternatives, null, null), leaf(other, alternatives, null, null), group(inner, alternatives, "AND"),
			leaf(deep, inner, null, null));

		var result = new ServerEligibilityJudgments().judge(rules, smallCompany());

		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(result.outcome().needsSourceReview()).isFalse();
		assertThat(result.outcome().judgments()).containsEntry(alternatives, null).containsEntry(legacy, null)
			.containsEntry(other, null).containsEntry(inner, null).containsEntry(deep, null);
		// 잎 판정 근거는 그대로(원문 확인, 비교 칸 없음)
		assertThat(result.leaves().get(legacy).status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
	}

	/**
	 * 11-15 리뷰: 비교 칸이 빈 객체({})면 비교 정보가 있는 것으로 본다(BE2 어댑터·8.2 사유 SQL의 jsonb_typeof='object'와 같은 기준).
	 * 주제가 없어 판정은 못 하므로 원문 확인으로 합성에 남고, 그런 잎이 있는 OR 묶음도 빼지 않는다.
	 */
	@Test
	void 빈_비교_객체는_비교_정보_있음으로_보고_합성에_남긴다() {
		UUID alternatives = UUID.randomUUID(), other = UUID.randomUUID();
		var rules = List.of(group(root, null, "AND"), leaf(size, root, SMALL_MEDIUM, null), leaf(legacy, root, "{}", null),
			group(alternatives, root, "OR"), leaf(other, alternatives, "{}", null), leaf(underNot, alternatives, null, null));

		var result = new ServerEligibilityJudgments().judge(rules, smallCompany());

		assertThat(ServerEligibilityJudgments.comparisonMissing(result.leaves().get(legacy))).isFalse();
		assertThat(result.leaves().get(legacy).detail()).containsEntry("unsupported", "COMPARISON_SUBJECT_MISSING");
		assertThat(result.outcome().judgments()).containsEntry(legacy, JudgmentStatus.SOURCE_REVIEW_REQUIRED)
			.containsEntry(alternatives, JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
	}

	EligibilityRule typed(UUID id, UUID parent, String comparison, String ruleType) {
		return new EligibilityRule(id, parent, "CONDITION", null, true, "조건", "PARTICIPATING_COMPANY",
			comparison == null ? null : JSON.readTree(comparison), null, "postprocess/v2", "p", List.of(), ruleType);
	}

	static final String OTHER = "{\"subject\":\"OTHER\",\"operator\":\"LTE\"}";

	/** 11-15(BE2): AND 아래 공동수급 구성 조건 중 비교 정보 없음·OTHER는 단독 입찰 기준 판정 대상이 아니라 해당 없음이다. */
	@Test
	void AND_아래의_공동수급_구성_조건은_비교_정보가_없거나_OTHER면_해당_없음이다() {
		UUID members = UUID.randomUUID(), share = UUID.randomUUID();
		var rules = List.of(group(root, null, "AND"), leaf(size, root, SMALL_MEDIUM, null),
			typed(members, root, OTHER, "CONSORTIUM_CONDITION"), typed(share, root, null, "CONSORTIUM_CONDITION"));

		var result = new ServerEligibilityJudgments().judge(rules, smallCompany());

		assertThat(result.outcome().judgments()).containsEntry(members, null).containsEntry(share, null);
		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(result.outcome().needsSourceReview()).isFalse();
		// 잎 판정 근거는 그대로(원문 확인)
		assertThat(result.leaves().get(members).status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
	}

	/** OR 아래, 다른 유형·모르는 값·null, 비교할 수 있는 공동수급 조건, 공백이 붙은 값은 빼지 않는다(BE2 포트 원문 문자열을 정확히 비교). */
	@Test
	void 공동수급_제외는_AND_아래의_정확한_유형과_판정_불가_조건에만_적용한다() {
		UUID alternatives = UUID.randomUUID(), underOr = UUID.randomUUID(), participation = UUID.randomUUID(), unknown = UUID.randomUUID(),
			untyped = UUID.randomUUID(), spaced = UUID.randomUUID(), comparable = UUID.randomUUID();
		var rules = List.of(group(root, null, "AND"), leaf(size, root, SMALL_MEDIUM, null),
			group(alternatives, root, "OR"), typed(underOr, alternatives, OTHER, "CONSORTIUM_CONDITION"), leaf(region, alternatives, SMALL_MEDIUM, null),
			typed(participation, root, OTHER, "PARTICIPATION_ELIGIBILITY"), typed(unknown, root, OTHER, "SOMETHING_NEW"),
			typed(untyped, root, OTHER, null), typed(spaced, root, OTHER, " CONSORTIUM_CONDITION"),
			typed(comparable, root, SMALL_MEDIUM, "CONSORTIUM_CONDITION"));

		var result = new ServerEligibilityJudgments().judge(rules, smallCompany());

		assertThat(result.outcome().judgments()).containsEntry(underOr, JudgmentStatus.SOURCE_REVIEW_REQUIRED)
			.containsEntry(participation, JudgmentStatus.SOURCE_REVIEW_REQUIRED).containsEntry(unknown, JudgmentStatus.SOURCE_REVIEW_REQUIRED)
			.containsEntry(untyped, JudgmentStatus.SOURCE_REVIEW_REQUIRED).containsEntry(spaced, JudgmentStatus.SOURCE_REVIEW_REQUIRED)
			.containsEntry(comparable, JudgmentStatus.SATISFIED);
		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
	}

	/** 하위 중 하나라도 비교 정보가 있으면 OR 묶음은 지금처럼 판정에 남는다(남은 대안으로 결론이 뒤집히지 않게). */
	@Test
	void 비교_정보가_있는_대안이_하나라도_있으면_OR_묶음은_그대로_남는다() {
		UUID alternatives = UUID.randomUUID();
		var large = new ServerEligibilityJudgments.Inputs(List.of(), List.of(), "LARGE", false, dates, DataBasis.PUBLIC_ONLY, null);
		var rules = List.of(group(root, null, "AND"), group(alternatives, root, "OR"),
			leaf(legacy, alternatives, null, null), leaf(size, alternatives, SMALL_MEDIUM, null));

		var result = new ServerEligibilityJudgments().judge(rules, large);

		assertThat(result.outcome().judgments()).containsEntry(alternatives, JudgmentStatus.SOURCE_REVIEW_REQUIRED)
			.containsEntry(legacy, JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
	}

	/** OR 안의 OR은 빼지 않는다: 바깥 OR의 다른 대안 결과만 남아 결론이 뒤집힐 수 있다. 맨 위·AND 아래 묶음만 뺀다. */
	@Test
	void OR_아래의_OR_묶음은_하위가_모두_비교_정보_없음이어도_빼지_않는다() {
		UUID outer = UUID.randomUUID(), nested = UUID.randomUUID(), other = UUID.randomUUID();
		var large = new ServerEligibilityJudgments.Inputs(List.of(), List.of(), "LARGE", false, dates, DataBasis.PUBLIC_ONLY, null);
		var rules = List.of(group(root, null, "AND"), group(outer, root, "OR"), group(nested, outer, "OR"),
			leaf(legacy, nested, null, null), leaf(other, nested, null, null), leaf(size, outer, SMALL_MEDIUM, null));

		var result = new ServerEligibilityJudgments().judge(rules, large);

		assertThat(result.outcome().judgments()).containsEntry(nested, JudgmentStatus.SOURCE_REVIEW_REQUIRED)
			.containsEntry(outer, JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(result.outcome().summary()).as("참가 제한으로 뒤집히지 않는다").isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
	}

	@Test
	void 비교_정보가_있지만_판정하지_못한_조건은_지금처럼_원문_확인으로_합성한다() {
		// OTHER·정형 판정 없는 지역은 AI가 조건을 인식했지만 판정 못 한 것이라 합성에 남는다
		var rules = List.of(group(root, null, "AND"), leaf(size, root, SMALL_MEDIUM, null),
			leaf(underNot, root, "{\"subject\":\"OTHER\",\"operator\":\"EQ\"}", null), leaf(region, root, "{\"subject\":\"REGION\",\"operator\":\"EQ\"}", null));

		var result = new ServerEligibilityJudgments().judge(rules, smallCompany());

		assertThat(result.outcome().summary()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(result.outcome().judgments()).containsEntry(underNot, JudgmentStatus.SOURCE_REVIEW_REQUIRED)
			.containsEntry(region, JudgmentStatus.SOURCE_REVIEW_REQUIRED);
	}

	@Test
	void 고정_트리_밖_부모나_중복_규칙은_거절한다() {
		var orphan = List.of(leaf(size, UUID.randomUUID(), null, null));
		assertThatThrownBy(() -> new ServerEligibilityJudgments().judge(orphan, inputs(null))).isInstanceOf(IllegalArgumentException.class);
		var duplicate = List.of(leaf(size, null, null, null), leaf(size, null, null, null));
		assertThatThrownBy(() -> new ServerEligibilityJudgments().judge(duplicate, inputs(null))).isInstanceOf(IllegalArgumentException.class);
	}
}
