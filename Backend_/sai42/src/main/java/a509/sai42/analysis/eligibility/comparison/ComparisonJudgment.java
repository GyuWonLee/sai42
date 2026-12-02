package a509.sai42.analysis.eligibility.comparison;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.input.NoticeFixedInputSource.NoticeDates;

/**
 * 010 비교 조건 하나의 서버 판정(11-11). 102 판정 근거에 남길 값({@code detail})과 회원 보완 안내({@code supplements})를 함께 준다.
 * <ul>
 *   <li>충족 → {@link JudgmentStatus#SATISFIED}</li>
 *   <li>기업 쪽 값이 없거나 모자람(실적 부족·인증 없음·완료일·유효기간 모름) → {@link JudgmentStatus#COMPANY_INFO_REQUIRED}.
 *       고정 프로필에 없는 실적·인증이 있을 수 있어 "참가 제한"으로 단정하지 않는다</li>
 *   <li>인증은 있으나 기준일에 유효하지 않음 → {@link JudgmentStatus#ACTION_REQUIRED}(갱신 등 조치)</li>
 *   <li>공개 값으로 명확히 어긋남(예: 대기업에 중소기업 요구) → {@link JudgmentStatus#PARTICIPATION_RESTRICTED}</li>
 *   <li>공고 쪽 조건을 해석할 수 없음·기준일 모름 → {@link JudgmentStatus#SOURCE_REVIEW_REQUIRED}</li>
 * </ul>
 */
public record ComparisonJudgment(JudgmentStatus status, String reasonCode, Map<String, String> detail, List<String> supplements,
								 java.util.Set<java.util.UUID> supportingEvidence) {

	/** 근거 없는 판정(기존 호출). 충족 판정의 근거는 {@link #withEvidence}로 붙인다. */
	public ComparisonJudgment(JudgmentStatus status, String reasonCode, Map<String, String> detail, List<String> supplements) {
		this(status, reasonCode, detail, supplements, java.util.Set.of());
	}

	/** 해석하지 못한 조건의 판정 사유({@link #unsupported}). 세부 원인은 detail.unsupported에 있다. */
	public static final String UNSUPPORTED = "COMPARISON_UNSUPPORTED";

	/** 보완 안내(BE1 11-11 확정 문구의 코드). */
	public static final String SUPPLEMENT_COMPLETED_DATE = "COMPLETED_DATE_INPUT";
	public static final String SUPPLEMENT_CONTRACT_DATE = "CONTRACT_DATE_INPUT";
	public static final String SUPPLEMENT_CERT_VALIDITY = "CERT_VALIDITY_INPUT";
	public static final String SUPPLEMENT_CERTIFICATION = "CERTIFICATION_INPUT";
	public static final String SUPPLEMENT_PERFORMANCE = "PERFORMANCE_INPUT";
	public static final String SUPPLEMENT_COMPANY_SIZE = "COMPANY_SIZE_INPUT";

	static final ZoneId KST = ZoneId.of("Asia/Seoul");

	public ComparisonJudgment {
		Objects.requireNonNull(status);
		Objects.requireNonNull(reasonCode);
		detail = detail == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(detail));
		supplements = supplements == null ? List.of() : List.copyOf(supplements);
		// 충족을 뒷받침한 회사 근거(056 ID, 11-13): 판정기가 실제로 센 실적·인증·규모 항목의 근거만. 충족이 아니면 비어 있다
		supportingEvidence = supportingEvidence == null ? java.util.Set.of()
			: Collections.unmodifiableSet(new java.util.LinkedHashSet<>(supportingEvidence));
		if (status != JudgmentStatus.SATISFIED && !supportingEvidence.isEmpty()) {
			throw new IllegalArgumentException("Supporting evidence is only for a satisfied judgment");
		}
	}

	/** 충족 판정에 그 판정이 실제로 센 회사 근거(056 ID)를 붙인다. 충족이 아니면 그대로 둔다. */
	public ComparisonJudgment withEvidence(java.util.Collection<java.util.UUID> evidenceIds) {
		if (status != JudgmentStatus.SATISFIED || evidenceIds == null || evidenceIds.isEmpty()) return this;
		return new ComparisonJudgment(status, reasonCode, detail, supplements, new java.util.LinkedHashSet<>(evidenceIds));
	}

	static ComparisonJudgment of(JudgmentStatus status, String reason, Map<String, String> detail, String... supplements) {
		return new ComparisonJudgment(status, reason, detail, List.of(supplements));
	}

	/** 해석하지 못한 조건은 공고 원문 확인으로 둔다. */
	public static ComparisonJudgment unsupported(String reason) {
		return of(JudgmentStatus.SOURCE_REVIEW_REQUIRED, UNSUPPORTED, Map.of("unsupported", reason));
	}

	static LocalDate kst(Instant at) {
		return at == null ? null : at.atZone(KST).toLocalDate();
	}

	/** 자격 기준일(등록 마감, 없으면 입찰 마감)의 한국 날짜. 모르면 null. */
	static LocalDate deadline(NoticeDates dates) {
		return dates == null ? null : kst(dates.eligibilityDeadline());
	}
}
