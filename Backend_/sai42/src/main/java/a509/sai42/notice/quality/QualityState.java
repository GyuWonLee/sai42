package a509.sai42.notice.quality;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 공고 버전의 현재 품질(003 {@code overall_status}·{@code quality_state_json})과 015 품질 전이 봉투
 * ({@code {"overall_status": …, "quality_state_json": {네 키}}}, ERD 015 CHECK·{@code fn_check_quality_state_json}).
 * 키·허용값은 기존 사전 그대로이며 새 키를 두지 않는다.
 */
public record QualityState(String overallStatus, String collectionStatus, String extractionStatus,
						   String normalizationStatus, String reviewStatus) {

	public static final Set<String> OVERALL = Set.of("NOT_READY", "READY", "NEEDS_REVIEW", "BLOCKED");
	public static final Set<String> STAGE = Set.of("NOT_STARTED", "RUNNING", "SUCCEEDED", "PARTIAL", "FAILED",
		"NOT_APPLICABLE");
	public static final Set<String> REVIEW = Set.of("UNREVIEWED", "IN_REVIEW", "APPROVED", "REJECTED", "REVOKED");

	public QualityState {
		require(OVERALL, overallStatus, "overallStatus");
		require(STAGE, collectionStatus, "collectionStatus");
		require(STAGE, extractionStatus, "extractionStatus");
		require(STAGE, normalizationStatus, "normalizationStatus");
		require(REVIEW, reviewStatus, "reviewStatus");
	}

	/**
	 * 공고 목록 행으로 003을 처음 만들 때의 초기 품질: 수집 RUNNING(필수 입력 확보 전이라 SUCCEEDED 아님), 추출·정규화
	 * NOT_STARTED, 검수 UNREVIEWED, 전체 NOT_READY. ERD 11-03 개정 9항·BE3 11-03 회신 5항의 "진행 중 초기값 RUNNING"
	 * 방향이다. 어떤 입력이 공고별 필수인지와 RUNNING을 끝내는 전이 기준은 아직 BE2 제안 단계라 이 값만으로 정하지 않는다.
	 */
	public static QualityState initialCollecting() {
		return new QualityState("NOT_READY", "RUNNING", "NOT_STARTED", "NOT_STARTED", "UNREVIEWED");
	}

	/** 003 {@code quality_state_json} 본문(네 키). */
	public Map<String, Object> stateJson() {
		Map<String, Object> json = new LinkedHashMap<>();
		json.put("collection_status", collectionStatus);
		json.put("extraction_status", extractionStatus);
		json.put("normalization_status", normalizationStatus);
		json.put("review_status", reviewStatus);
		return json;
	}

	/** 015 {@code previous/next_quality_json} 봉투. */
	public Map<String, Object> envelope() {
		Map<String, Object> json = new LinkedHashMap<>();
		json.put("overall_status", overallStatus);
		json.put("quality_state_json", stateJson());
		return json;
	}

	/** 003 두 컬럼 값으로 만든다. */
	public static QualityState of(String overallStatus, Map<String, Object> stateJson) {
		Objects.requireNonNull(stateJson, "stateJson");
		return new QualityState(overallStatus, text(stateJson, "collection_status"),
			text(stateJson, "extraction_status"), text(stateJson, "normalization_status"),
			text(stateJson, "review_status"));
	}

	private static String text(Map<String, Object> json, String key) {
		Object value = json.get(key);
		if (!(value instanceof String text)) {
			throw new IllegalArgumentException("품질 상태에 " + key + " 문자열이 없습니다.");
		}
		return text;
	}

	private static void require(Set<String> allowed, String value, String name) {
		if (value == null || !allowed.contains(value)) {
			throw new IllegalArgumentException(name + " 값이 사전에 없습니다: " + value);
		}
	}
}
