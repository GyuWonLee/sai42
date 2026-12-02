package a509.sai42.analysis.eligibility.comparison;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Set;

import tools.jackson.databind.JsonNode;

/**
 * 010 비교 조건을 판정기가 쓰는 모양으로 정규화한다.
 * 계약에 정의된 칸 이름만 읽는다: {@code subject}·{@code operator}·{@code unit}·{@code targetCode}·{@code referenceBasis}·{@code referenceDate}·
 * {@code lookback{amount,unit}}·{@code performanceDateBasis}·{@code vatBasis}·{@code jointPerformance}·{@code performanceAggregation},
 * 값은 {@code requiredValue}. 모르는 값·{@code OTHER}·형식 오류·칸 없음(옛 010 행)은 판정하지 않는다({@link Parsed#unsupported()}).
 * 기본값은 {@code NOT_SPECIFIED}에만 쓴다. 화폐 배수는 다시 해석하지 않고 {@code requiredValue}(원 정수)만 믿는다.
 */
public record ComparisonCondition(Subject subject, Operator operator, Unit unit, BigDecimal requiredValue, String targetCode,
	ReferenceBasis referenceBasis, LocalDate explicitReferenceDate, Lookback lookback, DateBasis performanceDateBasis,
	VatBasis vatBasis, JointPerformance jointPerformance, Aggregation aggregation) {

	/** 판정하는 주제. 기업 규모는 인증과 분리된 {@code COMPANY_SIZE}다. */
	public enum Subject { PERFORMANCE, CERTIFICATION, COMPANY_SIZE }
	public enum Operator { GTE, GT, LTE, LT, EQ, EXISTS;
		/** "이상·초과"(하한) 조건인지. 단일 실적 판정은 하한 조건만 한다. */
		public boolean isLowerBound() { return this == GTE || this == GT; }
	}
	public enum Unit { COUNT, KRW }
	public enum ReferenceBasis { NOTICE_DATE, REGISTRATION_DEADLINE, BID_DEADLINE, EXPLICIT_DATE, NOT_SPECIFIED }
	public enum DateBasis { COMPLETION, CONTRACT, NOT_SPECIFIED }
	public enum VatBasis { INCLUDED, EXCLUDED, NOT_SPECIFIED }
	public enum JointPerformance { ALLOWED, NOT_ALLOWED, CONDITIONAL, NOT_SPECIFIED }
	public enum Aggregation { SINGLE_RECORD, SUM, NOT_SPECIFIED }
	public enum LookbackUnit { YEAR, MONTH }

	/** 기간 조건 {@code [기준일 − amount, 기준일]}(양끝 포함). */
	public record Lookback(int amount, LookbackUnit unit) {
		public Lookback {
			if (amount <= 0) throw new IllegalArgumentException("lookback amount must be positive");
			Objects.requireNonNull(unit);
		}

		/** 달력 기준 빼기(없는 날은 그 달 마지막 날로, {@link LocalDate#minusYears}·{@link LocalDate#minusMonths}). */
		public LocalDate start(LocalDate reference) {
			return unit == LookbackUnit.YEAR ? reference.minusYears(amount) : reference.minusMonths(amount);
		}
	}

	/** 해석 결과: 조건 또는 판정하지 않는 이유(사유 코드). */
	public record Parsed(ComparisonCondition condition, String unsupported) {
		public Parsed {
			if ((condition == null) == (unsupported == null)) throw new IllegalArgumentException("Exactly one of condition and reason");
		}
		public boolean supported() { return condition != null; }
	}

	/** 기업 규모 요구 대상 코드({@code COMPANY_SIZE}의 {@code targetCode}). */
	public static final Set<String> COMPANY_SIZE_TARGETS = Set.of("SMALL_MEDIUM", "SMALL", "MICRO");

	/** 비교 칸 자체가 없음(AI가 비교 정보를 내지 않은 조건). 자격 합성에서 뺀다. */
	public static final String COMPARISON_MISSING = "COMPARISON_MISSING";

	private static final Set<String> NOT_JUDGED_SUBJECTS = Set.of("INDUSTRY_LICENSE", "REGION", "SANCTION", "OTHER");

	public static Parsed parse(JsonNode comparison, JsonNode requiredValue) {
		if (comparison == null || !comparison.isObject()) return unsupported(COMPARISON_MISSING);
		String subjectText = text(comparison, "subject");
		if (subjectText == null) return unsupported("COMPARISON_SUBJECT_MISSING");
		// 면허·업종·지역은 정형 포트로, 제재는 정형 제재 필터로 판정한다. 기타는 판정하지 않는다
		if (NOT_JUDGED_SUBJECTS.contains(subjectText)) return unsupported("SUBJECT_NOT_JUDGED_BY_COMPARISON:" + subjectText);
		Subject subject = value(Subject.class, subjectText);
		if (subject == null) return unsupported("SUBJECT_UNSUPPORTED:" + subjectText);
		Operator operator = value(Operator.class, text(comparison, "operator"));
		if (operator == null) return unsupported("OPERATOR_UNSUPPORTED:" + text(comparison, "operator"));

		if (subject == Subject.CERTIFICATION || subject == Subject.COMPANY_SIZE) {
			String prefix = subject.name();
			if (operator != Operator.EXISTS) return unsupported(prefix + "_OPERATOR_UNSUPPORTED:" + operator);
			String target = text(comparison, "targetCode");
			if (target == null) return unsupported(prefix + "_TARGET_MISSING");
			// 규모는 COMPANY_SIZE로만 받는다. 인증에 규모 코드가 오면 옛 표현이라 판정하지 않는다
			// ("중소기업만 참여"와 "중소기업 확인서(SME_CONFIRMATION) 보유"는 다른 조건)
			boolean sizeTarget = COMPANY_SIZE_TARGETS.contains(target);
			if (subject == Subject.COMPANY_SIZE && !sizeTarget) return unsupported("COMPANY_SIZE_TARGET_UNSUPPORTED:" + target);
			if (subject == Subject.CERTIFICATION && sizeTarget) return unsupported("CERTIFICATION_TARGET_IS_COMPANY_SIZE:" + target);
			var reference = reference(comparison);
			if (reference == null) return unsupported("REFERENCE_BASIS_UNSUPPORTED");
			return new Parsed(new ComparisonCondition(subject, operator, null, null, target, reference.basis(), reference.date(), null,
				null, null, null, null), null);
		}

		Unit unit = value(Unit.class, text(comparison, "unit"));
		if (unit == null || operator == Operator.EXISTS) return unsupported("PERFORMANCE_UNIT_OR_OPERATOR_UNSUPPORTED");
		if (requiredValue == null || !requiredValue.isNumber() || requiredValue.decimalValue().signum() < 0)
			return unsupported("REQUIRED_VALUE_NOT_NUMBER");
		var reference = reference(comparison);
		if (reference == null) return unsupported("REFERENCE_BASIS_UNSUPPORTED");
		if (!comparison.has("lookback")) return unsupported("LOOKBACK_MISSING");
		Lookback lookback = null;
		JsonNode lookbackNode = comparison.get("lookback");
		if (!lookbackNode.isNull()) {
			if (!lookbackNode.path("amount").canConvertToInt() || !lookbackNode.path("amount").isIntegralNumber()
				|| lookbackNode.path("amount").asInt() <= 0) return unsupported("LOOKBACK_INVALID");
			LookbackUnit lookbackUnit = value(LookbackUnit.class, text(lookbackNode, "unit"));
			if (lookbackUnit == null) return unsupported("LOOKBACK_INVALID");
			lookback = new Lookback(lookbackNode.path("amount").asInt(), lookbackUnit);
		}
		DateBasis dateBasis = value(DateBasis.class, text(comparison, "performanceDateBasis"));
		JointPerformance joint = value(JointPerformance.class, text(comparison, "jointPerformance"));
		if (dateBasis == null) return unsupported("PERFORMANCE_DATE_BASIS_UNSUPPORTED");
		if (joint == null) return unsupported("JOINT_PERFORMANCE_UNSUPPORTED");
		VatBasis vat = null;
		Aggregation aggregation = null;
		if (unit == Unit.KRW) {
			vat = value(VatBasis.class, text(comparison, "vatBasis"));
			aggregation = value(Aggregation.class, text(comparison, "performanceAggregation"));
			if (vat == null) return unsupported("VAT_BASIS_UNSUPPORTED");
			if (aggregation == null) return unsupported("AGGREGATION_UNSUPPORTED");
		}
		return new Parsed(new ComparisonCondition(subject, operator, unit, requiredValue.decimalValue(), null, reference.basis(),
			reference.date(), lookback, dateBasis, vat, joint, aggregation), null);
	}

	private record Reference(ReferenceBasis basis, LocalDate date) {}

	/** {@code OTHER}·모르는 값·{@code EXPLICIT_DATE}인데 날짜 없음은 null(판정하지 않음). */
	private static Reference reference(JsonNode comparison) {
		ReferenceBasis basis = value(ReferenceBasis.class, text(comparison, "referenceBasis"));
		if (basis == null) return null;
		if (basis != ReferenceBasis.EXPLICIT_DATE) return new Reference(basis, null);
		String date = text(comparison, "referenceDate");
		try {
			return date == null ? null : new Reference(basis, LocalDate.parse(date));
		} catch (DateTimeParseException ex) {
			return null;
		}
	}

	private static Parsed unsupported(String reason) {
		return new Parsed(null, reason);
	}

	private static String text(JsonNode node, String field) {
		JsonNode value = node.get(field);
		return value != null && value.isString() && !value.asString().isBlank() ? value.asString().strip() : null;
	}

	/** 모르는 값과 {@code OTHER}는 null(판정 불가). */
	private static <E extends Enum<E>> E value(Class<E> type, String text) {
		if (text == null || "OTHER".equals(text)) return null;
		for (E constant : type.getEnumConstants()) if (constant.name().equals(text)) return constant;
		return null;
	}
}
