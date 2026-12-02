package a509.sai42.analysis.eligibility.comparison;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.eligibility.comparison.ComparisonCondition.Aggregation;
import a509.sai42.analysis.eligibility.comparison.ComparisonCondition.DateBasis;
import a509.sai42.analysis.eligibility.comparison.ComparisonCondition.JointPerformance;
import a509.sai42.analysis.eligibility.comparison.ComparisonCondition.Operator;
import a509.sai42.analysis.eligibility.comparison.ComparisonCondition.Unit;
import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;
import a509.sai42.company.api.PerformanceRecord;

/**
 * 실적 조건 판정. 고정 프로필 실적({@link PerformanceRecord})을 "인정 확정"·"인정 불명"·"제외"로 나눠
 * 확정 실적만으로 충족이면 충족, 불명 실적을 모두 인정해도 미달이면 미충족, 그 사이는 판정 불가로 둔다.
 * <ul>
 *   <li>기준일: 공고 명시일 우선, 명시 없음은 공고일(최초 게시일) — 기본값 적용 사실을 근거에 남긴다. 기간 {@code [기준일 − N, 기준일]} 양끝 포함.</li>
 *   <li>실적 날짜: 완료 기준(명시 없음 포함)은 {@code COMPLETED}+{@code completedDate}, 계약 기준은 {@code contractDate}.
 *       값이 없으면 인정 불명(완료일·계약일 보완 안내). 진행 중·중단은 완료 기준에서 제외.</li>
 *   <li>공동수급: 허용·명시 없음 → 공동 실적도 기업 귀속 금액({@code COMPANY_SHARE})으로 인정. 불허 → 공동 실적 제외. 조건부 → 공동 실적은 인정 불명.
 *       참여 형태를 모르거나 하도급이면 단독으로 보지 않고 인정 불명. 금액은 기업 귀속 금액(단독은 전체 계약 금액도 귀속)만 쓴다.</li>
 *   <li>금액(원): 실적의 부가세 포함 여부를 알 수 없어 연산자별 범위로 본다 — 충족은 금액÷1.1, 미충족은 금액×1.1로 확인하고 사이는 판정 불가.
 *       {@code EQ}는 판정하지 않는다. 단일·합계: {@code SINGLE_RECORD}는 한 건, {@code SUM}은 합계, 명시 없음은 둘의 결론이 같을 때만.</li>
 * </ul>
 */
public final class PerformanceJudge {

	static final BigDecimal VAT = new BigDecimal("1.1");
	private static final MathContext MATH = MathContext.DECIMAL64;

	private enum Recognition { CERTAIN, UNCERTAIN, EXCLUDED }

	private record Counted(PerformanceRecord record, Recognition recognition, BigDecimal amount) {}

	public ComparisonJudgment judge(ComparisonCondition condition, List<PerformanceRecord> records, NoticeDates dates) {
		Objects.requireNonNull(condition);
		Map<String, String> detail = new LinkedHashMap<>();
		boolean defaulted = condition.referenceBasis() == ComparisonCondition.ReferenceBasis.NOT_SPECIFIED;
		LocalDate reference = defaulted ? (dates == null ? null : ComparisonJudgment.kst(dates.noticeDateBasis()))
			: CertificationJudge.referenceDate(condition, dates);
		detail.put("referenceBasis", condition.referenceBasis().name());
		detail.put("appliedReferenceBasis", defaulted ? "NOTICE_DATE" : condition.referenceBasis().name());
		detail.put("referenceDefaultApplied", Boolean.toString(defaulted));
		detail.put("referenceDate", reference == null ? null : reference.toString());
		if (reference == null) return ComparisonJudgment.of(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "REFERENCE_DATE_UNKNOWN", detail);
		LocalDate start = condition.lookback() == null ? null : condition.lookback().start(reference);
		detail.put("windowStart", start == null ? null : start.toString());
		DateBasis dateBasis = condition.performanceDateBasis() == DateBasis.CONTRACT ? DateBasis.CONTRACT : DateBasis.COMPLETION;
		detail.put("appliedDateBasis", dateBasis.name());
		if (condition.unit() == Unit.KRW) {
			if (condition.operator() == Operator.EQ) return ComparisonJudgment.unsupported("KRW_EQUALITY_UNSUPPORTED");
			detail.put("vatBasis", condition.vatBasis().name());
			detail.put("aggregation", condition.aggregation().name());
		}

		Set<String> supplements = new LinkedHashSet<>();
		var counted = (records == null ? List.<PerformanceRecord>of() : records).stream()
			.map(r -> classify(r, condition, dateBasis, start, reference, supplements)).toList();
		long certain = counted.stream().filter(c -> c.recognition() == Recognition.CERTAIN).count();
		long uncertain = counted.stream().filter(c -> c.recognition() == Recognition.UNCERTAIN).count();
		detail.put("certainRecords", Long.toString(certain));
		detail.put("uncertainRecords", Long.toString(uncertain));

		Outcome outcome = condition.unit() == Unit.COUNT
			? compare(condition.operator(), BigDecimal.valueOf(certain), BigDecimal.valueOf(certain + uncertain), condition.requiredValue())
			: amount(condition, counted);
		return switch (outcome) {
			// 충족 근거(11-13): 충족을 확정한 것은 확정(CERTAIN) 인정 실적뿐이므로 그 실적들의 056 근거만 싣는다
			case MET -> ComparisonJudgment.of(JudgmentStatus.SATISFIED, "PERFORMANCE_MET", detail).withEvidence(counted.stream()
				.filter(c -> c.recognition() == Recognition.CERTAIN).flatMap(c -> c.record().evidenceIds().stream()).toList());
			case NOT_MET -> new ComparisonJudgment(JudgmentStatus.COMPANY_INFO_REQUIRED, "PERFORMANCE_NOT_MET", detail,
				List.of(ComparisonJudgment.SUPPLEMENT_PERFORMANCE));
			case UNDETERMINED -> {
				if (supplements.isEmpty()) supplements.add(ComparisonJudgment.SUPPLEMENT_PERFORMANCE);
				yield new ComparisonJudgment(JudgmentStatus.COMPANY_INFO_REQUIRED, "PERFORMANCE_UNDETERMINED", detail, List.copyOf(supplements));
			}
		};
	}

	private enum Outcome { MET, NOT_MET, UNDETERMINED }

	private Counted classify(PerformanceRecord record, ComparisonCondition condition, DateBasis dateBasis, LocalDate start,
							 LocalDate reference, Set<String> supplements) {
		// 날짜
		LocalDate date;
		if (dateBasis == DateBasis.CONTRACT) {
			date = record.contractDate();
			if (date == null) { supplements.add(ComparisonJudgment.SUPPLEMENT_CONTRACT_DATE); return uncertain(record, condition); }
		} else {
			if (record.completionStatus() == PerformanceRecord.CompletionStatus.IN_PROGRESS
				|| record.completionStatus() == PerformanceRecord.CompletionStatus.STOPPED) return new Counted(record, Recognition.EXCLUDED, null);
			date = record.completedDate();
			if (record.completionStatus() == null || date == null) {
				supplements.add(ComparisonJudgment.SUPPLEMENT_COMPLETED_DATE);
				return uncertain(record, condition);
			}
		}
		if (date.isAfter(reference) || start != null && date.isBefore(start)) return new Counted(record, Recognition.EXCLUDED, null);
		// 공동수급
		var role = record.partyRole();
		boolean joint = role == PerformanceRecord.PartyRole.JOINT_LEAD || role == PerformanceRecord.PartyRole.JOINT_MEMBER;
		if (role == null || role == PerformanceRecord.PartyRole.SUBCONTRACTOR) return uncertain(record, condition);
		if (joint && condition.jointPerformance() == JointPerformance.NOT_ALLOWED) return new Counted(record, Recognition.EXCLUDED, null);
		if (joint && condition.jointPerformance() == JointPerformance.CONDITIONAL) return uncertain(record, condition);
		return new Counted(record, Recognition.CERTAIN, companyAmount(record));
	}

	private Counted uncertain(PerformanceRecord record, ComparisonCondition condition) {
		return new Counted(record, Recognition.UNCERTAIN, companyAmount(record));
	}

	/**
	 * 기업 귀속 금액: COMPANY_SHARE, 또는 단독 계약의 전체 금액. 그 밖은 모름(null).
	 * 합의 문구는 "COMPANY_SHARE 금액"이지만, 단독({@code SOLE}) 계약의 전체 계약 금액은 지분 100%라 기업 귀속 금액과 같다
	 * 근거는 BE1·BE3 협의로 {@code SOLE}에 한해 허용한 예외다. BE1 {@code PerformanceRecord}의 일반 원칙은
	 * "TOTAL_CONTRACT는 그대로 기업 금액으로 쓰지 않는다", "partyRole만으로 amountScope를 추정하지 않는다"이므로
	 * 단독 외(공동·하도급·모름)의 전체 금액은 쓰지 않는다.
	 */
	static BigDecimal companyAmount(PerformanceRecord record) {
		if (record.amount() == null) return null;
		if (record.amountScope() == PerformanceRecord.AmountScope.COMPANY_SHARE) return BigDecimal.valueOf(record.amount());
		if (record.amountScope() == PerformanceRecord.AmountScope.TOTAL_CONTRACT && record.partyRole() == PerformanceRecord.PartyRole.SOLE)
			return BigDecimal.valueOf(record.amount());
		return null;
	}

	private Outcome amount(ComparisonCondition condition, List<Counted> counted) {
		Operator operator = condition.operator();
		BigDecimal required = condition.requiredValue();
		// 합계: 확정 금액 합(모르는 금액은 0) ~ 확정+불명 금액 합(모르는 금액이 있으면 상한 없음)
		BigDecimal sumLow = BigDecimal.ZERO, sumHigh = BigDecimal.ZERO;
		boolean unbounded = false;
		for (var c : counted) {
			if (c.recognition() == Recognition.EXCLUDED) continue;
			if (c.amount() == null) { unbounded = true; continue; }
			if (c.recognition() == Recognition.CERTAIN) sumLow = sumLow.add(c.amount());
			sumHigh = sumHigh.add(c.amount());
		}
		Outcome sum = compareAmount(operator, sumLow, unbounded ? null : sumHigh, required);
		// 단일: 한 건이라도 충족이 확정 / 모든 후보가 미달이 확정
		Outcome single = single(operator, counted, required);
		return switch (condition.aggregation()) {
			case SUM -> sum;
			case SINGLE_RECORD -> single;
			case NOT_SPECIFIED -> single == Outcome.MET && operator.isLowerBound() ? Outcome.MET
				: sum == Outcome.NOT_MET && operator.isLowerBound() ? Outcome.NOT_MET : Outcome.UNDETERMINED;
		};
	}

	private Outcome single(Operator operator, List<Counted> counted, BigDecimal required) {
		if (!operator.isLowerBound()) return Outcome.UNDETERMINED;
		boolean allBelow = true;
		for (var c : counted) {
			if (c.recognition() == Recognition.EXCLUDED) continue;
			if (c.amount() == null) { allBelow = false; continue; }
			Outcome one = compareAmount(operator, c.amount(), c.amount(), required);
			if (one == Outcome.MET && c.recognition() == Recognition.CERTAIN) return Outcome.MET;
			if (one != Outcome.NOT_MET) allBelow = false;
		}
		return allBelow ? Outcome.NOT_MET : Outcome.UNDETERMINED;
	}

	/** 금액 범위 비교(부가세 불명): 충족 확인은 low÷1.1, 미충족 확인은 high×1.1. high가 null이면 상한 없음. */
	static Outcome compareAmount(Operator operator, BigDecimal low, BigDecimal high, BigDecimal required) {
		BigDecimal lowExVat = low.divide(VAT, MATH);
		BigDecimal highWithVat = high == null ? null : high.multiply(VAT);
		return switch (operator) {
			case GTE -> lowExVat.compareTo(required) >= 0 ? Outcome.MET
				: highWithVat != null && highWithVat.compareTo(required) < 0 ? Outcome.NOT_MET : Outcome.UNDETERMINED;
			case GT -> lowExVat.compareTo(required) > 0 ? Outcome.MET
				: highWithVat != null && highWithVat.compareTo(required) <= 0 ? Outcome.NOT_MET : Outcome.UNDETERMINED;
			case LTE -> highWithVat != null && highWithVat.compareTo(required) <= 0 ? Outcome.MET
				: lowExVat.compareTo(required) > 0 ? Outcome.NOT_MET : Outcome.UNDETERMINED;
			case LT -> highWithVat != null && highWithVat.compareTo(required) < 0 ? Outcome.MET
				: lowExVat.compareTo(required) >= 0 ? Outcome.NOT_MET : Outcome.UNDETERMINED;
			default -> Outcome.UNDETERMINED;
		};
	}

	/** 건수 비교(부가세 없음): low = 확정 건수, high = 확정+불명 건수. */
	static Outcome compare(Operator operator, BigDecimal low, BigDecimal high, BigDecimal required) {
		return switch (operator) {
			case GTE -> low.compareTo(required) >= 0 ? Outcome.MET : high.compareTo(required) < 0 ? Outcome.NOT_MET : Outcome.UNDETERMINED;
			case GT -> low.compareTo(required) > 0 ? Outcome.MET : high.compareTo(required) <= 0 ? Outcome.NOT_MET : Outcome.UNDETERMINED;
			case LTE -> high.compareTo(required) <= 0 ? Outcome.MET : low.compareTo(required) > 0 ? Outcome.NOT_MET : Outcome.UNDETERMINED;
			case LT -> high.compareTo(required) < 0 ? Outcome.MET : low.compareTo(required) >= 0 ? Outcome.NOT_MET : Outcome.UNDETERMINED;
			case EQ -> low.equals(high) ? (low.compareTo(required) == 0 ? Outcome.MET : Outcome.NOT_MET)
				: required.compareTo(low) < 0 || required.compareTo(high) > 0 ? Outcome.NOT_MET : Outcome.UNDETERMINED;
			default -> Outcome.UNDETERMINED;
		};
	}
}
