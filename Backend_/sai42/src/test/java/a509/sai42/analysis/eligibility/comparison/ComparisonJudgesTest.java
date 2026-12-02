package a509.sai42.analysis.eligibility.comparison;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.eligibility.comparison.CertificationJudge.CompanyCertification;
import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.AmountBasis;
import a509.sai42.company.api.PerformanceRecord.AmountScope;
import a509.sai42.company.api.PerformanceRecord.CompletionStatus;
import a509.sai42.company.api.PerformanceRecord.PartyRole;

/** 010 비교 조건 해석·인증/규모·실적 판정(11-11 합의 규칙). */
class ComparisonJudgesTest {

	final JsonMapper json = new JsonMapper();
	// 최초 게시 2026-10-27, 등록 마감 2026-11-20(KST), 입찰 마감 2026-11-25
	final NoticeDates dates = new NoticeDates(Instant.parse("2026-11-09T06:47:00Z"), Instant.parse("2026-10-27T10:34:00Z"),
		Instant.parse("2026-11-20T06:00:00Z"), Instant.parse("2026-11-25T01:00:00Z"));

	ComparisonCondition parse(String comparison, String required) {
		var parsed = ComparisonCondition.parse(json.readTree(comparison), required == null ? null : json.readTree(required));
		assertThat(parsed.supported()).as(parsed.unsupported()).isTrue();
		return parsed.condition();
	}

	// ---- 해석 ----

	@Test
	void 합의한_칸만_읽고_모르는_값_OTHER_칸_없음은_판정하지_않는다() {
		assertThat(ComparisonCondition.parse(json.readTree("{\"subject\":\"PERFORMANCE\",\"operator\":\"GTE\",\"unit\":\"COUNT\"}"),
			json.readTree("2")).unsupported()).as("옛 010 행(새 칸 없음)").isEqualTo("REFERENCE_BASIS_UNSUPPORTED");
		assertThat(ComparisonCondition.parse(json.readTree("{\"subject\":\"SANCTION\",\"operator\":\"NOT_EXISTS\"}"), null).unsupported())
			.startsWith("SUBJECT_NOT_JUDGED_BY_COMPARISON");
		String base = "{\"subject\":\"PERFORMANCE\",\"operator\":\"GTE\",\"unit\":\"COUNT\",\"referenceBasis\":\"%s\",\"lookback\":%s,"
			+ "\"performanceDateBasis\":\"%s\",\"jointPerformance\":\"ALLOWED\"}";
		assertThat(ComparisonCondition.parse(json.readTree(base.formatted("OTHER", "null", "COMPLETION")), json.readTree("2")).supported()).isFalse();
		assertThat(ComparisonCondition.parse(json.readTree(base.formatted("NOTICE_DATE", "{\"amount\":0,\"unit\":\"YEAR\"}", "COMPLETION")),
			json.readTree("2")).unsupported()).isEqualTo("LOOKBACK_INVALID");
		assertThat(ComparisonCondition.parse(json.readTree(base.formatted("NOTICE_DATE", "null", "OTHER")), json.readTree("2")).supported()).isFalse();
		assertThat(ComparisonCondition.parse(json.readTree(base.formatted("NOTICE_DATE", "null", "COMPLETION")), json.readTree("\"두 건\""))
			.unsupported()).isEqualTo("REQUIRED_VALUE_NOT_NUMBER");
		var ok = parse(base.formatted("NOTICE_DATE", "{\"amount\":3,\"unit\":\"YEAR\"}", "NOT_SPECIFIED"), "2");
		assertThat(ok.lookback().start(LocalDate.of(2028, 2, 29))).as("윤년 말일은 그 달 마지막 날").isEqualTo(LocalDate.of(2025, 2, 28));
	}

	// ---- 인증·규모 ----

	ComparisonCondition certification(String target, String basis) {
		return parse("{\"subject\":\"CERTIFICATION\",\"operator\":\"EXISTS\",\"targetCode\":\"" + target + "\",\"referenceBasis\":\"" + basis + "\"}", null);
	}

	ComparisonCondition companySize(String target, String basis) {
		return parse("{\"subject\":\"COMPANY_SIZE\",\"operator\":\"EXISTS\",\"targetCode\":\"" + target + "\",\"referenceBasis\":\"" + basis
			+ "\",\"unit\":null}", null);
	}

	@Test
	void 규모는_COMPANY_SIZE로만_받고_인증에_실린_규모_코드는_판정하지_않는다() {
		String sizeAsCertification = "{\"subject\":\"CERTIFICATION\",\"operator\":\"EXISTS\",\"targetCode\":\"SMALL_MEDIUM\",\"referenceBasis\":\"NOT_SPECIFIED\"}";
		assertThat(ComparisonCondition.parse(json.readTree(sizeAsCertification), null).unsupported())
			.isEqualTo("CERTIFICATION_TARGET_IS_COMPANY_SIZE:SMALL_MEDIUM");
		assertThat(ComparisonCondition.parse(json.readTree(
			"{\"subject\":\"COMPANY_SIZE\",\"operator\":\"EXISTS\",\"targetCode\":\"SME_CONFIRMATION\",\"referenceBasis\":\"NOT_SPECIFIED\"}"), null)
			.unsupported()).isEqualTo("COMPANY_SIZE_TARGET_UNSUPPORTED:SME_CONFIRMATION");
		assertThat(ComparisonCondition.parse(json.readTree(
			"{\"subject\":\"COMPANY_SIZE\",\"operator\":\"GTE\",\"targetCode\":\"SMALL\",\"referenceBasis\":\"NOT_SPECIFIED\"}"), null)
			.unsupported()).isEqualTo("COMPANY_SIZE_OPERATOR_UNSUPPORTED:GTE");
		// 확인서(인증)는 규모와 다른 조건: SME_CONFIRMATION은 여전히 인증으로 판정한다
		assertThat(certification("SME_CONFIRMATION", "NOT_SPECIFIED").subject()).isEqualTo(ComparisonCondition.Subject.CERTIFICATION);
		// 해석기를 거치지 않고 만든 인증+규모 코드 조건도 판정기가 판정하지 않는다
		var direct = new ComparisonCondition(ComparisonCondition.Subject.CERTIFICATION, ComparisonCondition.Operator.EXISTS, null, null,
			"SMALL", ComparisonCondition.ReferenceBasis.NOT_SPECIFIED, null, null, null, null, null, null);
		assertThat(new CertificationJudge().judge(direct, List.of(), "SMALL", false, dates, DataBasis.COMPANY_SHARED).detail())
			.containsEntry("unsupported", "CERTIFICATION_TARGET_IS_COMPANY_SIZE:SMALL");
	}

	@Test
	void 인증은_기준일에_유효한지_보고_발급일로_시작을_대신하며_모르면_보완을_안내한다() {
		var judge = new CertificationJudge();
		var condition = certification("ISO_27001", "NOT_SPECIFIED");
		var valid = judge.judge(condition, List.of(new CompanyCertification("ISO_27001", LocalDate.of(2025, 1, 1), null,
			LocalDate.of(2027, 12, 31), false, false)), null, false, dates, DataBasis.COMPANY_SHARED);
		assertThat(valid.status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(valid.detail()).containsEntry("startBasis", "ISSUE_DATE").containsEntry("referenceDate", "2026-11-20");
		assertThat(judge.judge(condition, List.of(new CompanyCertification("ISO_27001", null, LocalDate.of(2025, 1, 1), null, true, false)),
			null, false, dates, DataBasis.COMPANY_SHARED).detail()).as("무기한").containsEntry("end", "NO_EXPIRY");
		var unknown = judge.judge(condition, List.of(new CompanyCertification("ISO_27001", null, null, LocalDate.of(2027, 1, 1), false, false)),
			null, false, dates, DataBasis.COMPANY_SHARED);
		assertThat(unknown.status()).isEqualTo(JudgmentStatus.COMPANY_INFO_REQUIRED);
		assertThat(unknown.supplements()).containsExactly(ComparisonJudgment.SUPPLEMENT_CERT_VALIDITY);
		var expired = judge.judge(condition, List.of(new CompanyCertification("ISO_27001", LocalDate.of(2023, 1, 1), null,
			LocalDate.of(2026, 11, 19), false, false)), null, false, dates, DataBasis.COMPANY_SHARED);
		assertThat(expired.status()).isEqualTo(JudgmentStatus.ACTION_REQUIRED);
		// BE1 끝 조건은 입찰 마감(11-25) 기준 — 등록 마감(11-20)과 입찰 마감 사이에 만료되면 유효가 아니다
		var betweenDeadlines = judge.judge(condition, List.of(new CompanyCertification("ISO_27001", LocalDate.of(2023, 1, 1), null,
			LocalDate.of(2026, 11, 22), false, false)), null, false, dates, DataBasis.COMPANY_SHARED);
		assertThat(betweenDeadlines.status()).isEqualTo(JudgmentStatus.ACTION_REQUIRED);
		assertThat(betweenDeadlines.detail()).containsEntry("endReferenceDate", "2026-11-25");
		assertThat(judge.judge(condition, List.of(new CompanyCertification("ISO_27001", LocalDate.of(2023, 1, 1), null,
			LocalDate.of(2026, 11, 25), false, false)), null, false, dates, DataBasis.COMPANY_SHARED).status()).as("입찰 마감 당일까지 유효")
			.isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(judge.judge(condition, List.of(), null, false, dates, DataBasis.COMPANY_SHARED).reasonCode()).isEqualTo("CERTIFICATION_NOT_FOUND");
		// 공개 범위는 회원 입력 인증을 쓰지 않는다
		assertThat(judge.judge(condition, List.of(new CompanyCertification("ISO_27001", LocalDate.of(2025, 1, 1), null, null, true, true)),
			null, false, dates, DataBasis.PUBLIC_ONLY).reasonCode()).isEqualTo("CERTIFICATION_NOT_FOUND");
		// 제품 인증·목록 밖은 판정하지 않는다
		assertThat(judge.judge(certification("GS", "NOT_SPECIFIED"), List.of(), null, false, dates, DataBasis.COMPANY_SHARED).status())
			.isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
		assertThat(judge.judge(certification("ISO_14001", "NOT_SPECIFIED"), List.of(), null, false, dates, DataBasis.COMPANY_SHARED).detail())
			.containsEntry("unsupported", "CERTIFICATION_TARGET_UNSUPPORTED:ISO_14001");
	}

	@Test
	void 인증_기준일은_마감_하나가_없으면_남은_마감으로_시작과_끝을_본다() {
		var judge = new CertificationJudge();
		var condition = certification("ISO_27001", "NOT_SPECIFIED");
		var cert = List.of(new CompanyCertification("ISO_27001", LocalDate.of(2023, 1, 1), null, LocalDate.of(2026, 11, 22), false, false));
		// 입찰 마감 없음: 시작·끝 모두 등록 마감(11-20) → 11-22 만료는 유효
		var noBid = new NoticeDates(dates.noticePublishedAt(), dates.originalNoticePublishedAt(), dates.registrationDeadlineAt(), null);
		var withoutBid = judge.judge(condition, cert, null, false, noBid, DataBasis.COMPANY_SHARED);
		assertThat(withoutBid.status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(withoutBid.detail()).containsEntry("referenceDate", "2026-11-20").containsEntry("endReferenceDate", "2026-11-20");
		// 등록 마감 없음: 시작·끝 모두 입찰 마감(11-25) → 11-22 만료는 유효가 아니다
		var noRegistration = new NoticeDates(dates.noticePublishedAt(), dates.originalNoticePublishedAt(), null, dates.bidDeadlineAt());
		var withoutRegistration = judge.judge(condition, cert, null, false, noRegistration, DataBasis.COMPANY_SHARED);
		assertThat(withoutRegistration.status()).isEqualTo(JudgmentStatus.ACTION_REQUIRED);
		assertThat(withoutRegistration.detail()).containsEntry("referenceDate", "2026-11-25").containsEntry("endReferenceDate", "2026-11-25");
		// 두 마감 모두 없음: 보류
		var neither = new NoticeDates(dates.noticePublishedAt(), dates.originalNoticePublishedAt(), null, null);
		assertThat(judge.judge(condition, cert, null, false, neither, DataBasis.COMPANY_SHARED).reasonCode()).isEqualTo("REFERENCE_DATE_UNKNOWN");
	}

	@Test
	void 규모는_요구_세부에_맞춰_충족_판정불가_참가제한을_나눈다() {
		var judge = new CertificationJudge();
		JudgmentStatus sme = judge.judge(companySize("SMALL_MEDIUM", "NOT_SPECIFIED"), List.of(), "MICRO", false, dates, DataBasis.COMPANY_SHARED).status();
		assertThat(sme).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(judge.judge(companySize("SMALL", "NOT_SPECIFIED"), List.of(), "SMALL_MEDIUM", false, dates, DataBasis.COMPANY_SHARED).reasonCode())
			.isEqualTo("COMPANY_SIZE_DETAIL_REQUIRED");
		assertThat(judge.judge(companySize("MICRO", "NOT_SPECIFIED"), List.of(), "SMALL", false, dates, DataBasis.COMPANY_SHARED).reasonCode())
			.as("소상공인 요구에 소기업은 판정 불가").isEqualTo("COMPANY_SIZE_DETAIL_REQUIRED");
		assertThat(judge.judge(companySize("SMALL", "NOT_SPECIFIED"), List.of(), "MICRO", false, dates, DataBasis.COMPANY_SHARED).status())
			.isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(judge.judge(companySize("SMALL_MEDIUM", "NOT_SPECIFIED"), List.of(), "LARGE", false, dates, DataBasis.COMPANY_SHARED).status())
			.isEqualTo(JudgmentStatus.PARTICIPATION_RESTRICTED);
		// BE1 대기업·중견이 회원 입력이면 참가 제한이 아니라 회사 정보 확인, 근거에 규모 출처를 남긴다
		var memberLarge = judge.judge(companySize("SMALL_MEDIUM", "NOT_SPECIFIED"), List.of(), "MIDDLE_STANDING", true, dates,
			DataBasis.COMPANY_SHARED);
		assertThat(memberLarge.status()).isEqualTo(JudgmentStatus.COMPANY_INFO_REQUIRED);
		assertThat(memberLarge.reasonCode()).isEqualTo("COMPANY_SIZE_NOT_ELIGIBLE_BY_MEMBER_INPUT");
		assertThat(memberLarge.detail()).containsEntry("sizeSource", "MEMBER_INPUT");
		assertThat(judge.judge(companySize("SMALL_MEDIUM", "NOT_SPECIFIED"), List.of(), "SMALL", true, dates, DataBasis.PUBLIC_ONLY).reasonCode())
			.as("공개 범위는 회원 입력 규모를 쓰지 않음").isEqualTo("COMPANY_SIZE_UNKNOWN");
		// 기준일을 모르면 규모도 충족·참가 제한으로 내지 않고 보류한다
		for (String size : List.of("MICRO", "LARGE")) {
			var unknownDate = judge.judge(companySize("SMALL_MEDIUM", "REGISTRATION_DEADLINE"), List.of(), size, false, NoticeDates.UNKNOWN,
				DataBasis.COMPANY_SHARED);
			assertThat(unknownDate.status()).as(size).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
			assertThat(unknownDate.reasonCode()).isEqualTo("REFERENCE_DATE_UNKNOWN");
		}
	}

	// ---- 실적 ----

	static PerformanceRecord record(PartyRole role, Long amount, AmountScope scope, CompletionStatus status, LocalDate completed, LocalDate contract) {
		AmountBasis basis = amount == null ? AmountBasis.NONE : AmountBasis.SOURCE_STATED;
		return new PerformanceRecord(UUID.randomUUID(), PerformanceRecord.PerformanceType.PROCUREMENT_CONTRACT, "사업", "기관", amount,
			amount == null ? null : "KRW", null, null, "USER_SUPPLEMENT", "VERIFIED", role, null, amount == null ? AmountScope.UNKNOWN : scope,
			basis, amount == null ? null : "USER_SUPPLEMENT", amount == null ? null : Instant.parse("2026-11-01T00:00:00Z"), List.of(),
			null, null, null, null, contract, status, completed);
	}

	ComparisonCondition performance(String unit, String operator, String reference, String lookback, String dateBasis, String joint,
									String aggregation, String required) {
		String krw = "KRW".equals(unit) ? ",\"vatBasis\":\"NOT_SPECIFIED\",\"performanceAggregation\":\"" + aggregation + "\"" : "";
		return parse("{\"subject\":\"PERFORMANCE\",\"operator\":\"" + operator + "\",\"unit\":\"" + unit + "\",\"referenceBasis\":\"" + reference
			+ "\",\"lookback\":" + lookback + ",\"performanceDateBasis\":\"" + dateBasis + "\",\"jointPerformance\":\"" + joint + "\"" + krw + "}", required);
	}

	@Test
	void 건수는_공고일_기본_기준과_기간_양끝을_적용하고_불명_실적이_결론을_바꿀_때만_판정하지_않는다() {
		var judge = new PerformanceJudge();
		var condition = performance("COUNT", "GTE", "NOT_SPECIFIED", "{\"amount\":3,\"unit\":\"YEAR\"}", "NOT_SPECIFIED", "ALLOWED", null, "2");
		var onStart = record(PartyRole.SOLE, null, null, CompletionStatus.COMPLETED, LocalDate.of(2023, 10, 27), null);
		var recent = record(PartyRole.JOINT_MEMBER, null, null, CompletionStatus.COMPLETED, LocalDate.of(2026, 5, 1), null);
		var old = record(PartyRole.SOLE, null, null, CompletionStatus.COMPLETED, LocalDate.of(2023, 10, 26), null);
		var met = judge.judge(condition, List.of(onStart, recent, old), dates);
		assertThat(met.status()).isEqualTo(JudgmentStatus.SATISFIED);
		assertThat(met.detail()).containsEntry("referenceDefaultApplied", "true").containsEntry("appliedReferenceBasis", "NOTICE_DATE")
			.containsEntry("referenceDate", "2026-10-27").containsEntry("windowStart", "2023-10-27").containsEntry("certainRecords", "2");
		// 완료일 모름은 인정 불명: 확정 1 + 불명 1 → 판정 불가, 완료일 보완 안내
		var unknown = record(PartyRole.SOLE, null, null, null, null, null);
		var undetermined = judge.judge(condition, List.of(onStart, unknown), dates);
		assertThat(undetermined.reasonCode()).isEqualTo("PERFORMANCE_UNDETERMINED");
		assertThat(undetermined.supplements()).containsExactly(ComparisonJudgment.SUPPLEMENT_COMPLETED_DATE);
		// 진행 중은 완료 기준에서 제외 → 확정 1 + 불명 0 → 미충족
		assertThat(judge.judge(condition, List.of(onStart, record(PartyRole.SOLE, null, null, CompletionStatus.IN_PROGRESS, null, null)), dates)
			.reasonCode()).isEqualTo("PERFORMANCE_NOT_MET");
		// 공동수급 불허는 공동 실적 제외, 조건부는 불명
		var notAllowed = performance("COUNT", "GTE", "NOT_SPECIFIED", "null", "COMPLETION", "NOT_ALLOWED", null, "2");
		assertThat(judge.judge(notAllowed, List.of(onStart, recent), dates).reasonCode()).isEqualTo("PERFORMANCE_NOT_MET");
		var conditional = performance("COUNT", "GTE", "NOT_SPECIFIED", "null", "COMPLETION", "CONDITIONAL", null, "2");
		assertThat(judge.judge(conditional, List.of(onStart, recent), dates).reasonCode()).isEqualTo("PERFORMANCE_UNDETERMINED");
		// 계약 기준은 계약일, 없으면 계약일 보완
		var contract = performance("COUNT", "GTE", "BID_DEADLINE", "null", "CONTRACT", "ALLOWED", null, "1");
		assertThat(judge.judge(contract, List.of(record(PartyRole.SOLE, null, null, null, null, null)), dates).supplements())
			.containsExactly(ComparisonJudgment.SUPPLEMENT_CONTRACT_DATE);
	}

	@Test
	void 금액은_부가세_범위와_단일_합계_구분을_적용한다() {
		var judge = new PerformanceJudge();
		var a = record(PartyRole.SOLE, 330_000_000L, AmountScope.TOTAL_CONTRACT, CompletionStatus.COMPLETED, LocalDate.of(2025, 1, 1), null);
		var b = record(PartyRole.JOINT_LEAD, 200_000_000L, AmountScope.COMPANY_SHARE, CompletionStatus.COMPLETED, LocalDate.of(2025, 6, 1), null);
		String window = "{\"amount\":3,\"unit\":\"YEAR\"}";
		// 3억 이상: 단일 3.3억÷1.1 = 3억 → 충족
		assertThat(judge.judge(performance("KRW", "GTE", "NOTICE_DATE", window, "COMPLETION", "ALLOWED", "SINGLE_RECORD", "300000000"),
			List.of(a), dates).status()).isEqualTo(JudgmentStatus.SATISFIED);
		// 3.2억 이상: 3.3억÷1.1 < 3.2억 이지만 ×1.1 ≥ 3.2억 → 부가세 여부만으로 결론이 갈려 판정 불가
		assertThat(judge.judge(performance("KRW", "GTE", "NOTICE_DATE", window, "COMPLETION", "ALLOWED", "SINGLE_RECORD", "320000000"),
			List.of(a), dates).reasonCode()).isEqualTo("PERFORMANCE_UNDETERMINED");
		// 합계 5억 이상: (3.3+2)÷1.1 ≈ 4.82억 < 5억, ×1.1 = 5.83억 → 판정 불가 / 6억 이상: ×1.1 < 6억 → 미충족
		assertThat(judge.judge(performance("KRW", "GTE", "NOTICE_DATE", window, "COMPLETION", "ALLOWED", "SUM", "600000000"),
			List.of(a, b), dates).reasonCode()).isEqualTo("PERFORMANCE_NOT_MET");
		assertThat(judge.judge(performance("KRW", "GTE", "NOTICE_DATE", window, "COMPLETION", "ALLOWED", "SUM", "400000000"),
			List.of(a, b), dates).status()).isEqualTo(JudgmentStatus.SATISFIED);
		// 명시 없음: 단일로 충족이면 충족, 합계로도 미달이면 미충족, 그 사이 판정 불가
		var notSpecified = performance("KRW", "GTE", "NOTICE_DATE", window, "COMPLETION", "ALLOWED", "NOT_SPECIFIED", "400000000");
		assertThat(judge.judge(notSpecified, List.of(a, b), dates).reasonCode()).isEqualTo("PERFORMANCE_UNDETERMINED");
		// 공동 실적의 전체 계약 금액은 기업 몫이 아니라 모름 → 합계 상한 없음 → 미충족으로 단정하지 않음
		var jointTotal = record(PartyRole.JOINT_MEMBER, 900_000_000L, AmountScope.TOTAL_CONTRACT, CompletionStatus.COMPLETED,
			LocalDate.of(2025, 6, 1), null);
		assertThat(judge.judge(performance("KRW", "GTE", "NOTICE_DATE", window, "COMPLETION", "ALLOWED", "SUM", "600000000"),
			List.of(a, jointTotal), dates).reasonCode()).isEqualTo("PERFORMANCE_UNDETERMINED");
		assertThat(PerformanceJudge.companyAmount(jointTotal)).isNull();
		assertThat(PerformanceJudge.companyAmount(a)).isEqualTo(BigDecimal.valueOf(330_000_000L));
		// 기준일 모름은 원문 확인
		assertThat(judge.judge(performance("KRW", "GTE", "REGISTRATION_DEADLINE", "null", "COMPLETION", "ALLOWED", "SUM", "1"),
			List.of(a), NoticeDates.UNKNOWN).status()).isEqualTo(JudgmentStatus.SOURCE_REVIEW_REQUIRED);
	}
}
