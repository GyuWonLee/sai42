package a509.sai42.company.api;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import a509.sai42.common.domain.DataBasis;

/**
 * 근거 범위별 확정 기업 프로필(ERD 053 FINALIZED 버전 + 054 항목). 최신 조회와 고정 버전 조회가 같은 형식을 쓴다.
 * <ul>
 *   <li>항목 순서: 표시 순서(054 display_order) → field → 범위 키(scope_key). 같은 버전을 다시 조회해도 같다</li>
 *   <li>같은 (field, scope)의 항목은 버전당 1개다(054 기본키). 중복을 합치거나 고르지 않는다</li>
 *   <li>scope는 수정할 수 없는 맵이고, 확정값(051)은 바뀌지 않으므로 같은 revision은 항상 같은 scope를 돌려준다</li>
 * </ul>
 *
 * @param revisionId         ERD 053 company_profile_revisions.id (`analysis` 모듈 FK 대상)
 * @param profileVersion     ERD 053 revision_no. 재분석 요청 sourceVersions.companyProfileVersion과 같은 값
 * @param profileHash        ERD 053 profile_hash. `analysis` 모듈이 다른 입력·규칙 버전과 함께 고정한다(이 값 하나로 전체 input_hash를 대신하지 않음)
 * @param basisAt            프로필 기준 시각
 * @param missingInformation 값이 하나도 없는 항목 키(ProfileFields). 범위별 누락(예: 특정 연도 매출)은 담지 않는다.
 *                           missingFields의 field를 모두 포함한다
 * @param profileFieldsVersion 이 버전을 확정할 때 쓴 항목 사전 버전(ProfileFields.VERSION, 053 고정본). 같은 revision은
 *                             항상 같은 값이다. 사전 버전 고정 전 형식이면 null
 * @param missingFields      값이 하나도 없는 공공 수집 항목과 그 이유(053 고정본). 이유가 없는 항목은 담지 않는다
 */
public record CompanyProfileSnapshot(
	UUID companyId,
	DataBasis dataBasis,
	UUID revisionId,
	long profileVersion,
	String profileHash,
	Instant basisAt,
	List<ProfileItem> items,
	List<String> missingInformation,
	String profileFieldsVersion,
	List<MissingField> missingFields
) {

	/**
	 * 사전 버전·값 없음 사유 추가 전 생성자와 호환한다(profileFieldsVersion null, missingFields 빈 목록).
	 */
	public CompanyProfileSnapshot(UUID companyId, DataBasis dataBasis, UUID revisionId, long profileVersion,
		String profileHash, Instant basisAt, List<ProfileItem> items, List<String> missingInformation) {
		this(companyId, dataBasis, revisionId, profileVersion, profileHash, basisAt, items, missingInformation, null,
			List.of());
	}

	public CompanyProfileSnapshot {
		Objects.requireNonNull(companyId, "companyId");
		Objects.requireNonNull(dataBasis, "dataBasis");
		Objects.requireNonNull(revisionId, "revisionId");
		Objects.requireNonNull(basisAt, "basisAt");
		if (profileHash == null || profileHash.isBlank()) {
			throw new IllegalArgumentException("profileHash가 필요합니다.");
		}
		if (profileVersion <= 0) {
			throw new IllegalArgumentException("profileVersion은 1 이상이어야 합니다.");
		}
		items = items == null ? List.of() : List.copyOf(items);
		missingInformation = missingInformation == null ? List.of() : List.copyOf(missingInformation);
		missingFields = missingFields == null ? List.of() : List.copyOf(missingFields);
	}

	/**
	 * 범위가 없는(scope가 빈) 항목. 범위 있는 값만 있으면 빈 값이며, 범위 있는 값의 첫 항목으로 대신하지 않는다.
	 * 범위 있는 항목(연도별 재무, 증서별 인증 등)은 {@link #items(String)}로 받는다.
	 */
	public Optional<ProfileItem> item(String field) {
		return items.stream().filter(item -> item.field().equals(field) && item.scope().isEmpty()).findFirst();
	}

	/**
	 * 같은 field의 모든 범위 값(예: 회계연도별 매출). 없으면 빈 목록.
	 */
	public List<ProfileItem> items(String field) {
		return items.stream().filter(item -> item.field().equals(field)).toList();
	}
}
