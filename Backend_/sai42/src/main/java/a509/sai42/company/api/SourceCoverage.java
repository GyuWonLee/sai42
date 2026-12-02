package a509.sai42.company.api;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 출처 하나의 수집 상태(ERD d_collection_state). 수행 이력·프로필과 같은 프로필 버전 기준이다.
 *
 * <p>소비 기준
 * <ul>
 *   <li>{@link CollectionState#SUCCEEDED}: 그 출처의 정의된 수집·처리가 정상 완료됨(0건 포함). 과업별 비교 가능까지 보장하지 않으며
 *       값이 MASKED·UNKNOWN이거나 부족한지는 항목별로 판단한다(`analysis` 모듈)</li>
 *   <li>{@link CollectionState#NOT_COLLECTED}·{@link CollectionState#FAILED}: 그 출처의 정보만 미확보. 다른 정상 출처로 가능한 비교는 막지 않는다</li>
 *   <li>{@link CollectionState#PARTIAL}: 일부만 완료. 완료되지 않은 하위 범위를 incompleteScopes에 구조화해 담는다(필수).
 *       v1에서 `analysis` 모듈은 그 범위가 필요한 대조를 비교 불가로 보수적으로 처리한다</li>
 *   <li>{@link CollectionState#NOT_APPLICABLE}: 근거가 확인된 비적용 출처(실패와 다름). 연결 DISABLED를 이 값으로 바꾸지 않는다</li>
 * </ul>
 *
 * @param source        출처 유형. 예: G2B_CONTRACT, NTIS_PROJECT, COMPANY_DOCUMENT, DART_COMPANY
 * @param state         이 프로필 버전에 채택된 수집 상태
 * @param collectedAt   수집 기준 시각. 수집 전이면 null
 * @param reason        완료 근거 요약 또는 미완료·실패·비적용 사유. 없으면 null
 * <p>incompleteScopes 형식(v1). 빈 값·중복·아래 외 형식은 생성 시 거절한다.
 * <ul>
 *   <li>{@code year:2024}: 연도 단위 조회 미완료</li>
 *   <li>{@code period:2024-01-01/2024-01-31}: 기간 단위 조회 미완료(양 끝 포함, 시작 ≤ 종료)</li>
 *   <li>{@code document:{문서 UUID}}: 문서 하나의 처리 미완료</li>
 * </ul>
 * 형식 추가는 계약 변경으로 먼저 공유한다. 소비자가 모르는 형식을 받으면 그 출처 전체를 미완료로 보수적으로 처리한다.
 *
 * @param incompleteScopes PARTIAL일 때 완료되지 않은 하위 범위 키(위 형식). 그 외 상태는 빈 목록
 * @param documentStage COMPANY_DOCUMENT의 처리 단계. 다른 출처는 null
 * @param latestAttempt 프로필 기준 시각(PerformanceSnapshot.basisAt)까지의 최근 시도. 예: 기존 채택 자료는 있는데 재시도가 실패.
 *                      고정 버전 출력이 바뀌지 않도록 기준 시각 이후 시도는 담지 않는다. 없으면 null
 */
public record SourceCoverage(String source, CollectionState state, Instant collectedAt, String reason,
							 List<String> incompleteScopes, DocumentStage documentStage, Attempt latestAttempt) {

	public static final String COMPANY_DOCUMENT = "COMPANY_DOCUMENT";

	/** 연도 단위 범위: year:{YYYY}. */
	public static final String SCOPE_YEAR = "year";
	/** 기간 단위 범위(양 끝 포함): period:{YYYY-MM-DD}/{YYYY-MM-DD}. */
	public static final String SCOPE_PERIOD = "period";
	/** 문서 하나: document:{UUID 소문자 표준형}. */
	public static final String SCOPE_DOCUMENT = "document";

	private static final Pattern YEAR = Pattern.compile("\\d{4}");
	private static final Pattern PERIOD = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})/(\\d{4}-\\d{2}-\\d{2})");

	public SourceCoverage {
		Objects.requireNonNull(source, "source");
		Objects.requireNonNull(state, "state");
		if (documentStage != null && !COMPANY_DOCUMENT.equals(source)) {
			throw new IllegalArgumentException("documentStage는 COMPANY_DOCUMENT 출처에만 씁니다.");
		}
		if (state == CollectionState.NOT_COLLECTED && collectedAt != null) {
			throw new IllegalArgumentException("수집 전 상태에는 collectedAt이 없어야 합니다.");
		}
		incompleteScopes = incompleteScopes == null ? List.of() : List.copyOf(incompleteScopes);
		if ((state == CollectionState.PARTIAL) == incompleteScopes.isEmpty()) {
			throw new IllegalArgumentException("PARTIAL만 완료되지 않은 하위 범위(incompleteScopes)를 가지며, PARTIAL이면 필수입니다.");
		}
		if (new HashSet<>(incompleteScopes).size() != incompleteScopes.size()) {
			throw new IllegalArgumentException("incompleteScopes에 중복된 범위가 있습니다.");
		}
		incompleteScopes.forEach(SourceCoverage::validateScope);
	}

	private static void validateScope(String scope) {
		int colon = scope.indexOf(':');
		String kind = colon < 0 ? "" : scope.substring(0, colon);
		String value = colon < 0 ? "" : scope.substring(colon + 1);
		boolean valid = switch (kind) {
			case SCOPE_YEAR -> YEAR.matcher(value).matches();
			case SCOPE_PERIOD -> isPeriod(value);
			case SCOPE_DOCUMENT -> isCanonicalUuid(value);
			default -> false;
		};
		if (!valid) {
			throw new IllegalArgumentException("지원하지 않는 incompleteScopes 형식입니다: " + scope);
		}
	}

	private static boolean isPeriod(String value) {
		Matcher matcher = PERIOD.matcher(value);
		if (!matcher.matches()) {
			return false;
		}
		try {
			return !LocalDate.parse(matcher.group(1)).isAfter(LocalDate.parse(matcher.group(2)));
		} catch (DateTimeParseException e) {
			return false;
		}
	}

	private static boolean isCanonicalUuid(String value) {
		try {
			return UUID.fromString(value).toString().equals(value);
		} catch (IllegalArgumentException e) {
			return false;
		}
	}

	/**
	 * ERD d_collection_state.
	 */
	public enum CollectionState {
		NOT_COLLECTED,
		FAILED,
		PARTIAL,
		SUCCEEDED,
		NOT_APPLICABLE
	}

	/**
	 * 기업 문서가 어디까지 처리됐는지. SUCCEEDED여도 ADOPTED 전이면 분석 근거로 채택된 것이 아니다.
	 */
	public enum DocumentStage {
		RECEIVED,
		EXTRACTED,
		REVIEWED,
		ADOPTED
	}

	/**
	 * @param attemptedAt 시도 시각
	 * @param state       시도 결과
	 * @param reason      실패·부분 완료 사유. 없으면 null
	 */
	public record Attempt(Instant attemptedAt, CollectionState state, String reason) {

		public Attempt {
			Objects.requireNonNull(attemptedAt, "attemptedAt");
			Objects.requireNonNull(state, "state");
		}
	}
}
