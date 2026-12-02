package a509.sai42.company.api;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

import a509.sai42.common.domain.DataBasis;

/**
 * `company` 제공: 분석 입력용 기업 프로필·수행 이력 조회(API 명세 4.9·6.9·10.1). 주 사용처는 `analysis` 모듈이다.
 *
 * <p>dataBasis는 호출자가 반드시 넘긴다. PUBLIC_ONLY면 공개 원천 데이터만(사용자 입력·기업 문서 근거 제외),
 * COMPANY_SHARED면 공개 데이터와 승인된 기업 회원이 입력·확인한 자료를 함께 반환한다.
 * 사용자 요청 경로에서 부를 때는 먼저 MembershipQueryService.requirePublicViewer로 받은 dataBasis를 그대로 쓴다.
 *
 * <p>트랜잭션: 모든 메서드는 REQUIRED·readOnly다. 호출자 트랜잭션이 있으면 참여하고 새 트랜잭션을 만들지 않는다.
 * 조회 메서드는 잠금을 잡지 않으므로, 버전 비교만으로 최종화 경합이 막히지 않는다.
 *
 * <p>최종화 경합(ERD 5.3 공통 잠금 계약 기준): 잠금 순서는 아래와 같다.
 * <ol>
 *   <li>무효화 경로만 invalidationId advisory lock(재요청 직렬화)</li>
 *   <li>영향 공고 체인(opportunity_id 오름차순) → 공고 버전((opportunity_id, revision_no) 오름차순)</li>
 *   <li>필요한 042 companies 행을 company_id 오름차순으로 FOR UPDATE(`company` 쓰기·`analysis` 최종화 공통)</li>
 *   <li>대상 전체를 (company_id, opportunity_id, data_basis) 오름차순으로 정렬해 fn_lock_company_opportunity_basis를
 *       모두 획득한 뒤, 같은 순서로 113 포인터를 잠그고(없으면 advisory lock으로 보호), 마지막에 분석 행을 id 오름차순으로 잠근다</li>
 * </ol>
 * <ul>
 *   <li>`company` 쓰기(근거·문서 삭제·철회, 권한 회수 등)가 추천 무효화를 함께 하면 영향 공고를 먼저 구해 1~2를 잡은 뒤
 *       기업 행을 잠근다. 기업 행을 잡은 뒤 무효화를 부르지 않는다. 공고를 건드리지 않는 순수 기업 업무만 기업 행부터 잠근다</li>
 *   <li>기업 행은 FOR UPDATE로 잡아 같은 기업의 `company` 쓰기·최종화를 직렬화한다(FOR SHARE끼리는 서로 막지 않음).
 *       기업·공고·basis 단위 직렬화는 4의 advisory lock이 맡는다</li>
 *   <li>`analysis` 최종화는 잠금 아래에서 {@link #findLatestProfileVersion}·{@link #findEvidenceAvailability}로 다시 확인하고
 *       고정 입력과 다르거나 추가 잠금이 필요하면 역순으로 잡지 않고 전체 롤백·제한 재시도한다</li>
 *   <li>대상 행이 없는 신규 생성 경합은 자연키 UNIQUE와 ON CONFLICT로 처리한다</li>
 * </ul>
 */
public interface CompanyProfileQueryService {

	/**
	 * 해당 근거 범위의 최신 확정 프로필. 아직 확정 프로필이 없으면 empty(정보 준비 중, ERD 053).
	 */
	Optional<CompanyProfileSnapshot> findLatestProfile(UUID companyId, DataBasis dataBasis);

	/**
	 * 최신 확정 프로필 버전만 조회한다(재분석 접수 대상 targetProfileVersion 계산용). 없으면 empty.
	 */
	OptionalLong findLatestProfileVersion(UUID companyId, DataBasis dataBasis);

	/**
	 * 최신 수행 이력(조달 계약·낙찰, R&amp;D 과제 등). 과제 단위로 묶어 반환하며 없으면 빈 목록.
	 * 미수집과 정상 0건을 구분하지 못하므로 분석 입력 고정에는 {@link #findPerformanceSnapshot}을 쓴다.
	 */
	List<PerformanceRecord> findPerformanceRecords(UUID companyId, DataBasis dataBasis);

	/**
	 * 특정 확정 프로필 버전(고정 입력). revisionId가 그 기업·근거 범위의 확정 버전이 아니면 empty.
	 * 확정 시 저장한 고정본을 그대로 반환하므로 같은 revisionId는 항상 같은 결과다(profileHash 포함).
	 */
	Optional<CompanyProfileSnapshot> findProfile(UUID companyId, DataBasis dataBasis, UUID revisionId);

	/**
	 * 확정 프로필 버전에 고정된 수행 이력과 출처별 수집 상태. 프로필과 수행 이력이 다른 시점으로 섞이지 않는다.
	 * records·sourceCoverage(latestAttempt 포함) 전체를 프로필 확정 시 고정본(053 frozen_inputs_json)으로 저장하고
	 * 그대로 반환한다. 확정 이후의 수집·재시도·정정으로 다시 계산하지 않는다.
	 * revisionId가 그 기업·근거 범위의 확정 버전이 아니면 empty. 조회 장애는 예외로 던지며 빈 결과로 바꾸지 않는다.
	 */
	Optional<PerformanceSnapshot> findPerformanceSnapshot(UUID companyId, DataBasis dataBasis, UUID revisionId);

	/**
	 * 고정 프로필 버전의 근거(056 ID, ProfileItem.evidenceIds) 현재 사용 가능 여부를 한 번에 조회한다. 요청 순서대로 ID마다 하나씩 반환하며,
	 * 조회 허용 범위 밖(없는 ID, 다른 기업·다른 버전, dataBasis 정책 밖) ID는 NOT_FOUND, 범위 안인데 연결 자료를 지금 쓸 수 없으면
	 * BLOCKED다({@link EvidenceAvailability}). 조회 장애는 예외로 던진다. 호출자 권한 확인은 호출하는 쪽이 따로 한다.
	 */
	List<EvidenceAvailability> findEvidenceAvailability(UUID companyId, DataBasis dataBasis, UUID revisionId,
		Collection<UUID> revisionEvidenceIds);

	/**
	 * 서로 다른 근거 ID를 한 번에 받을 수 있는 최대 개수.
	 */
	int MAX_REVISION_EVIDENCE = 100;

	/**
	 * 고정 프로필 버전 근거(056)의 고정 내용(본문·출처·위치·해시, {@link RevisionEvidence}). 요청 순서대로, 같은 ID는 한 번만 준다.
	 * 조회 허용 범위는 {@link #findEvidenceAvailability}와 같고 범위 밖 ID는 NOT_FOUND다(없는 ID, 다른 기업·다른 버전,
	 * PUBLIC_ONLY에서 회원 자료 근거). 사용 가능 여부와 무관하게 내용을 준다. readOnly·잠금 없음, 조회 장애는 예외로 던진다.
	 * 호출자 권한 확인은 호출하는 쪽이 따로 한다.
	 *
	 * @throws IllegalArgumentException 서로 다른 ID가 {@value #MAX_REVISION_EVIDENCE}개를 넘을 때
	 */
	List<RevisionEvidence> findRevisionEvidence(UUID companyId, DataBasis dataBasis, UUID revisionId,
		Collection<UUID> revisionEvidenceIds);
}
