package a509.sai42.notice.quality;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 003 overall_status 계산(정책 버전 {@value #VERSION}, ERD v4 overall_status v1 규칙 — DB-02 판단표 v2 3.2, BE3 11-04 회신).
 *
 * <ol>
 *   <li>단계 중 하나라도 FAILED, 또는 검수 REJECTED·REVOKED → BLOCKED</li>
 *   <li>단계 중 하나라도 PARTIAL, 또는 검수 IN_REVIEW → NEEDS_REVIEW</li>
 *   <li>필수 단계(수집·추출·정규화)가 모두 SUCCEEDED 또는 NOT_APPLICABLE이고 검수 APPROVED → READY</li>
 *   <li>그 외 → NOT_READY</li>
 * </ol>
 *
 * <p>READY만으로 분석을 허용하지 않는다(133 정책이 다시 검사). 파싱 성공만으로 APPROVED를 주지 않는다.</p>
 */
public final class NoticeQualityPolicy {

	public static final String VERSION = "notice-quality/v1";
	private static final Set<String> STAGE_DONE = Set.of("SUCCEEDED", "NOT_APPLICABLE");

	private NoticeQualityPolicy() {
	}

	public static String overall(String collection, String extraction, String normalization, String review) {
		List<String> stages = List.of(Objects.requireNonNull(collection, "collection"),
			Objects.requireNonNull(extraction, "extraction"), Objects.requireNonNull(normalization, "normalization"));
		Objects.requireNonNull(review, "review");
		if (stages.contains("FAILED") || "REJECTED".equals(review) || "REVOKED".equals(review)) {
			return "BLOCKED";
		}
		if (stages.contains("PARTIAL") || "IN_REVIEW".equals(review)) {
			return "NEEDS_REVIEW";
		}
		if (STAGE_DONE.containsAll(stages) && "APPROVED".equals(review)) {
			return "READY";
		}
		return "NOT_READY";
	}

	/** 단계 값만 바꾼 뒤 overall을 이 정책으로 다시 계산한 품질. */
	public static QualityState withStages(String collection, String extraction, String normalization, String review) {
		return new QualityState(overall(collection, extraction, normalization, review), collection, extraction,
			normalization, review);
	}
}
