package a509.sai42.analysis.eligibility.comparison;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;
import a509.sai42.common.domain.DataBasis;

/**
 * 인증·확인서({@code CERTIFICATION})와 기업 규모({@code COMPANY_SIZE}) 요구 판정(인증 사전 {@value #CERTIFICATION_DICTIONARY_VERSION}).
 * 기업 규모와 인증은 별도 조건으로 판정한다. 인증 조건에 규모 코드가 오면 판정하지 않는다.
 * <ul>
 *   <li>대상 코드: 확인서 9종·관리체계 4종은 보유 여부와 기준일 유효를 본다. {@code GS}·{@code CC}(제품 인증)는 v1에서 판정하지 않는다
 *       (제품 인증 요구와 기업 보유 요구를 아직 구분할 수 없음). 목록 밖·{@code OTHER}는 판정하지 않는다.</li>
 *   <li>기준일: 공고가 기준을 적었으면 그 날, 명시 없음({@code NOT_SPECIFIED})이면 자격 기준일(등록 마감, 없으면 입찰 마감).</li>
 *   <li>유효: 시작 = {@code validFrom}, 없으면 발급일({@code issueDate}) ≤ 기준일. 둘 다 없으면 판정 불가.
 *       끝 = 무기한({@code noExpiry})이면 만료 조건만 충족, 아니면 {@code validUntil} ≥ 입찰 마감(없으면 등록 마감, 공고가 기준을 적었으면 그 날), 없으면 판정 불가.</li>
 *   <li>규모: "중소기업"({@code SMALL_MEDIUM})은 중소·소·소상공인 충족. "소기업"({@code SMALL})은 소·소상공인 충족, 중소·모름은 판정 불가.
 *       "소상공인"({@code MICRO})은 소상공인만 충족, 소·중소·모름은 판정 불가. 대기업·중견은 공개 값이면 참가 제한, 회원 입력이면 회사 정보 확인.</li>
 *   <li>{@code PUBLIC_ONLY}에서는 회원 입력 값을 쓰지 않는다.</li>
 * </ul>
 */
public final class CertificationJudge {

	/** AI 추출 계약 certification_v6.json의 dictionaryVersion. */
	public static final String CERTIFICATION_DICTIONARY_VERSION = "2026-11-05.v6";
	static final Set<String> HELD_CERTIFICATIONS = Set.of("SME_CONFIRMATION", "DIRECT_PRODUCTION", "VENTURE", "INNOBIZ", "MAINBIZ",
		"WOMEN_OWNED", "DISABLED_OWNED", "SOCIAL_ENTERPRISE", "RESEARCH_INSTITUTE", "ISO_9001", "ISO_27001", "ISMS", "ISMS_P");
	static final Set<String> PRODUCT_CERTIFICATIONS = Set.of("GS", "CC");

	/** 고정 프로필의 인증 한 건({@code certifications}, 범위 {@code certType}). */
	public record CompanyCertification(String code, LocalDate issueDate, LocalDate validFrom, LocalDate validUntil, boolean noExpiry,
									   boolean memberInput, List<java.util.UUID> evidenceIds) {
		/** @param evidenceIds 이 인증 항목(050)의 056 근거 ID. 충족 판정의 근거로 실린다(11-13). 없으면 빈 목록 */
		public CompanyCertification {
			Objects.requireNonNull(code);
			evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
		}

		/** 근거 ID 없는 이전 형식(시험·기존 호출). */
		public CompanyCertification(String code, LocalDate issueDate, LocalDate validFrom, LocalDate validUntil, boolean noExpiry,
									boolean memberInput) {
			this(code, issueDate, validFrom, validUntil, noExpiry, memberInput, List.of());
		}
	}

	/**
	 * @param companySize 고정 프로필 {@code companySize} 코드(LARGE·MIDDLE_STANDING·SMALL_MEDIUM·SMALL·MICRO·UNKNOWN). 없으면 null
	 * @param sizeMemberInput 규모 값이 회원 입력인지
	 */
	public ComparisonJudgment judge(ComparisonCondition condition, List<CompanyCertification> certifications, String companySize,
									boolean sizeMemberInput, NoticeDates dates, DataBasis basis) {
		return judge(condition, certifications, companySize, sizeMemberInput, dates, basis, List.of());
	}

	/** @param companySizeEvidence 규모 항목(050 companySize)의 056 근거 ID. 규모 충족 판정의 근거로 실린다(11-13) */
	public ComparisonJudgment judge(ComparisonCondition condition, List<CompanyCertification> certifications, String companySize,
									boolean sizeMemberInput, NoticeDates dates, DataBasis basis, java.util.Collection<java.util.UUID> companySizeEvidence) {
		Objects.requireNonNull(condition);
		String target = condition.targetCode();
		Map<String, String> detail = new LinkedHashMap<>();
		detail.put("targetCode", target);
		detail.put("dictionaryVersion", CERTIFICATION_DICTIONARY_VERSION);
		LocalDate reference = referenceDate(condition, dates);
		detail.put("referenceBasis", condition.referenceBasis().name());
		detail.put("referenceDate", reference == null ? null : reference.toString());
		// 규모는 COMPANY_SIZE 조건으로만 판정한다. 해석기를 거치지 않은 조건도 같은 규칙을 지킨다
		boolean sizeCondition = condition.subject() == ComparisonCondition.Subject.COMPANY_SIZE;
		boolean sizeTarget = ComparisonCondition.COMPANY_SIZE_TARGETS.contains(target);
		if (sizeCondition && !sizeTarget) return ComparisonJudgment.unsupported("COMPANY_SIZE_TARGET_UNSUPPORTED:" + target);
		if (!sizeCondition && sizeTarget) return ComparisonJudgment.unsupported("CERTIFICATION_TARGET_IS_COMPANY_SIZE:" + target);
		// 기준일을 모르면 규모·인증 모두 보류한다(규모 분기가 기준일 검사를 건너뛰었다).
		// 규모 판정 자체는 날짜를 쓰지 않지만 의도한 동작이다: 규모 요구도 "기준일 시점 자격"이라 공고 날짜를 확인할 수 없는
		// 공고에서 규모만 충족·참가 제한으로 내면 같은 공고의 다른 조건(보류)과 기준이 갈린다. 날짜 없는 공고는 원문 확인으로 모은다
		if (reference == null && (sizeCondition || HELD_CERTIFICATIONS.contains(target)))
			return ComparisonJudgment.of(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "REFERENCE_DATE_UNKNOWN", detail);
		if (sizeCondition) {
			boolean excluded = basis == DataBasis.PUBLIC_ONLY && sizeMemberInput;
			return size(target, excluded ? null : companySize, !excluded && sizeMemberInput, detail).withEvidence(excluded ? List.of() : companySizeEvidence);
		}
		if (PRODUCT_CERTIFICATIONS.contains(target)) return ComparisonJudgment.unsupported("PRODUCT_CERTIFICATION_SCOPE_UNSUPPORTED:" + target);
		if (!HELD_CERTIFICATIONS.contains(target)) return ComparisonJudgment.unsupported("CERTIFICATION_TARGET_UNSUPPORTED:" + target);
		if (reference == null) return ComparisonJudgment.of(JudgmentStatus.SOURCE_REVIEW_REQUIRED, "REFERENCE_DATE_UNKNOWN", detail);
		// 끝 조건 기준일: 명시 없음이면 시작은 등록 마감(없으면 입찰 마감), 끝은 입찰 마감(없으면 등록 마감).
		// 등록 마감과 입찰 마감 사이에 만료되는 인증은 유효로 보지 않는다. 공고가 기준을 적었으면 그 날 하나로 본다.
		LocalDate endReference = endReferenceDate(condition, dates, reference);
		detail.put("endReferenceDate", endReference.toString());

		var held = (certifications == null ? List.<CompanyCertification>of() : certifications).stream()
			.filter(c -> c.code().equals(target)).filter(c -> basis != DataBasis.PUBLIC_ONLY || !c.memberInput()).toList();
		if (held.isEmpty()) {
			return ComparisonJudgment.of(JudgmentStatus.COMPANY_INFO_REQUIRED, "CERTIFICATION_NOT_FOUND", detail,
				ComparisonJudgment.SUPPLEMENT_CERTIFICATION);
		}
		boolean unknown = false;
		for (var certification : held) {
			LocalDate start = certification.validFrom() != null ? certification.validFrom() : certification.issueDate();
			if (start == null) { unknown = true; continue; }
			if (start.isAfter(reference)) continue;
			if (certification.noExpiry()) return valid(detail, certification, start);
			if (certification.validUntil() == null) { unknown = true; continue; }
			if (!certification.validUntil().isBefore(endReference)) return valid(detail, certification, start);
		}
		if (unknown) {
			return ComparisonJudgment.of(JudgmentStatus.COMPANY_INFO_REQUIRED, "CERTIFICATION_VALIDITY_UNKNOWN", detail,
				ComparisonJudgment.SUPPLEMENT_CERT_VALIDITY);
		}
		return ComparisonJudgment.of(JudgmentStatus.ACTION_REQUIRED, "CERTIFICATION_NOT_VALID_AT_REFERENCE", detail,
			ComparisonJudgment.SUPPLEMENT_CERT_VALIDITY);
	}

	private static ComparisonJudgment valid(Map<String, String> detail, CompanyCertification certification, LocalDate start) {
		detail.put("startBasis", certification.validFrom() != null ? "VALID_FROM" : "ISSUE_DATE");
		detail.put("start", start.toString());
		detail.put("end", certification.noExpiry() ? "NO_EXPIRY" : certification.validUntil().toString());
		detail.put("source", certification.memberInput() ? "MEMBER_INPUT" : "PUBLIC");
		return ComparisonJudgment.of(JudgmentStatus.SATISFIED, "CERTIFICATION_VALID_AT_REFERENCE", detail).withEvidence(certification.evidenceIds());
	}

	private static ComparisonJudgment size(String required, String company, boolean memberInput, Map<String, String> detail) {
		detail.put("companySize", company);
		detail.put("sizeSource", company == null ? null : memberInput ? "MEMBER_INPUT" : "PUBLIC");
		if (company == null || "UNKNOWN".equals(company)) {
			return ComparisonJudgment.of(JudgmentStatus.COMPANY_INFO_REQUIRED, "COMPANY_SIZE_UNKNOWN", detail,
				ComparisonJudgment.SUPPLEMENT_COMPANY_SIZE);
		}
		if ("LARGE".equals(company) || "MIDDLE_STANDING".equals(company)) {
			// 공공(금융위) 값은 중소기업 여부만 주므로 대기업·중견은 사실상 회원 입력이다. 참가 제한은 공개 값으로 명확히
			// 어긋날 때만 쓰고, 회원 입력이면 회사 정보 확인으로 둔다(BE1)
			return memberInput
				? ComparisonJudgment.of(JudgmentStatus.COMPANY_INFO_REQUIRED, "COMPANY_SIZE_NOT_ELIGIBLE_BY_MEMBER_INPUT", detail,
					ComparisonJudgment.SUPPLEMENT_COMPANY_SIZE)
				: ComparisonJudgment.of(JudgmentStatus.PARTICIPATION_RESTRICTED, "COMPANY_SIZE_NOT_ELIGIBLE", detail);
		}
		Set<String> satisfies = switch (required) {
			case "SMALL_MEDIUM" -> Set.of("SMALL_MEDIUM", "SMALL", "MICRO");
			case "SMALL" -> Set.of("SMALL", "MICRO");
			default -> Set.of("MICRO");
		};
		if (satisfies.contains(company)) return ComparisonJudgment.of(JudgmentStatus.SATISFIED, "COMPANY_SIZE_ELIGIBLE", detail);
		// 세부 규모 요구에 넓은 값(중소)만 있거나 더 큰 세부 값(소기업에 소상공인 요구)이면 세부를 확인해야 한다
		return ComparisonJudgment.of(JudgmentStatus.COMPANY_INFO_REQUIRED, "COMPANY_SIZE_DETAIL_REQUIRED", detail,
			ComparisonJudgment.SUPPLEMENT_COMPANY_SIZE);
	}

	/** 인증 끝 조건 기준일: 명시 없음이면 입찰 마감(없으면 등록 마감 = 시작 기준일), 그 밖은 시작 기준일과 같다. */
	static LocalDate endReferenceDate(ComparisonCondition condition, NoticeDates dates, LocalDate startReference) {
		if (condition.referenceBasis() != ComparisonCondition.ReferenceBasis.NOT_SPECIFIED || dates == null) return startReference;
		LocalDate bid = ComparisonJudgment.kst(dates.bidDeadlineAt());
		return bid != null ? bid : startReference;
	}

	/** 명시 없음은 자격 기준일, 그 밖은 공고가 적은 기준. 모르면 null. */
	static LocalDate referenceDate(ComparisonCondition condition, NoticeDates dates) {
		return switch (condition.referenceBasis()) {
			case NOT_SPECIFIED -> ComparisonJudgment.deadline(dates);
			case NOTICE_DATE -> dates == null ? null : ComparisonJudgment.kst(dates.noticeDateBasis());
			case REGISTRATION_DEADLINE -> dates == null ? null : ComparisonJudgment.kst(dates.registrationDeadlineAt());
			case BID_DEADLINE -> dates == null ? null : ComparisonJudgment.kst(dates.bidDeadlineAt());
			case EXPLICIT_DATE -> condition.explicitReferenceDate();
		};
	}
}
