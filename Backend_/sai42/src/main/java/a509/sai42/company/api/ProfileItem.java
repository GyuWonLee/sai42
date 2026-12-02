package a509.sai42.company.api;

import java.time.LocalDate;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 확정 프로필의 항목 하나(API 명세 6.9 항목과 같은 축). 같은 field라도 범위(scope)가 다르면 다른 항목이다
 * (예: 회계연도별 매출, 증서별 인증). 항목 사전 v2(2026-10-30) 기준.
 *
 * @param itemId             항목 ID(ERD 054 행)
 * @param field              항목 키. ProfileFields 상수
 * @param scope              값의 범위(ERD 051·054 scope_json, 키 이름순). 범위가 없는 항목은 빈 맵.
 *                           예: {"consolidation": "OFS", "fiscalYear": 2025}, {"certNo": "...", "certType": "ISO_27001"}.
 *                           기준일(effectiveDate)은 범위를 대신하지 않는다
 * @param value              값. 문자열·숫자·불린·목록·맵 중 하나(JSON으로 표현 가능한 값)
 * @param sourceType         출처 유형. 예: NTS_BUSINESS_STATUS, FSC_CORP_OUTLINE, G2B_VENDOR, USER_SUPPLEMENT, COMPANY_DOCUMENT
 * @param effectiveDate      값의 기준일. 모르면 null
 * @param verificationStatus 검증 상태. 예: PUBLIC_SOURCE_CONFIRMED, MEMBER_CONFIRMED, UNVERIFIED
 * @param evidenceIds        근거 ID(ERD 056 company_profile_revision_evidence). 없으면 빈 목록
 * @param resolutionStatus   대표값 결정 상태(ERD 051). CONFLICT는 같은 범위·기준의 공공 값과 회원 값이 다를 때다.
 *                           공공 출처끼리 다른 값은 출처 우선순위로 정해 RESOLVED다. 값이 없는 항목(INSUFFICIENT)은 항목으로
 *                           만들지 않고 CompanyProfileSnapshot.missingFields에 담는다
 */
public record ProfileItem(
	UUID itemId,
	String field,
	Map<String, Object> scope,
	Object value,
	String sourceType,
	LocalDate effectiveDate,
	String verificationStatus,
	List<UUID> evidenceIds,
	ResolutionStatus resolutionStatus
) {

	public ProfileItem {
		Objects.requireNonNull(itemId, "itemId");
		Objects.requireNonNull(field, "field");
		Objects.requireNonNull(sourceType, "sourceType");
		Objects.requireNonNull(verificationStatus, "verificationStatus");
		Objects.requireNonNull(resolutionStatus, "resolutionStatus");
		scope = scope == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(scope));
		evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
	}

	/**
	 * 충돌 표시 추가 전 생성자와 호환한다(RESOLVED).
	 */
	public ProfileItem(UUID itemId, String field, Map<String, Object> scope, Object value, String sourceType,
		LocalDate effectiveDate, String verificationStatus, List<UUID> evidenceIds) {
		this(itemId, field, scope, value, sourceType, effectiveDate, verificationStatus, evidenceIds,
			ResolutionStatus.RESOLVED);
	}

	/**
	 * 범위가 없는 항목(scope 빈 맵, RESOLVED). 범위 추가 전 생성자와 호환한다.
	 */
	public ProfileItem(UUID itemId, String field, Object value, String sourceType, LocalDate effectiveDate,
		String verificationStatus, List<UUID> evidenceIds) {
		this(itemId, field, Map.of(), value, sourceType, effectiveDate, verificationStatus, evidenceIds);
	}

	/**
	 * 항목으로 보이는 대표값 결정 상태(ERD d_resolved_profile_values_resolution_status 중 값이 있는 것).
	 */
	public enum ResolutionStatus {
		RESOLVED,
		CONFLICT
	}
}
