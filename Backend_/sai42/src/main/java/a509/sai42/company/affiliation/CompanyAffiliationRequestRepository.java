package a509.sai42.company.affiliation;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

import a509.sai42.company.affiliation.AffiliationEnums.RequestType;
import a509.sai42.company.affiliation.AffiliationEnums.Status;

public interface CompanyAffiliationRequestRepository extends JpaRepository<CompanyAffiliationRequest, UUID> {

	List<Status> OPEN_STATUSES = List.of(Status.DOCUMENTS_REQUIRED, Status.OPERATOR_REVIEW_PENDING,
		Status.RESUBMISSION_REQUIRED);

	List<CompanyAffiliationRequest> findByCompanyIdAndStatusInOrderById(UUID companyId, Collection<Status> statuses);

	/**
	 * 기업의 진행 중 요청(잠그지 않는 조회). 닫으려면 {@link #lockOpenByCompanyId}를 쓴다.
	 */
	default List<CompanyAffiliationRequest> findOpenByCompanyId(UUID companyId) {
		return findByCompanyIdAndStatusInOrderById(companyId, OPEN_STATUSES);
	}

	/*
	 * lockOpen* 조회는 진행 중 요청을 닫는 경로(첫 관리자 확정·이의제기 인정·탈퇴·관리자 변경)만 쓴다. 호출자는 기업 행을 잠근
	 * 트랜잭션 안에서 부르고, 요청 행도 ID 순으로 잠가(FOR UPDATE) 최신 version을 읽는다. 운영자 상세 조회의 자동 배정
	 * (기업 잠금 없이 version을 올림)이 그사이 커밋돼도 낙관적 잠금으로 종료 작업 전체가 412로 되돌려지지 않게 한다.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	List<CompanyAffiliationRequest> findForUpdateByCompanyIdAndStatusInOrderById(UUID companyId,
		Collection<Status> statuses);

	/**
	 * 기업의 진행 중 요청을 잠가 읽는다. 최초 관리자가 확정되거나 이의제기가 인정되면 다른 요청을 SUPERSEDED로 닫는다.
	 */
	default List<CompanyAffiliationRequest> lockOpenByCompanyId(UUID companyId) {
		return findForUpdateByCompanyIdAndStatusInOrderById(companyId, OPEN_STATUSES);
	}

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	List<CompanyAffiliationRequest> findForUpdateByCompanyIdAndRequesterUserIdAndStatusInOrderById(UUID companyId,
		UUID requesterUserId, Collection<Status> statuses);

	/**
	 * 그 사용자의 진행 중 요청(관리자 후보 소속 확인, 관리자 이의제기)을 잠가 읽는다. 요청자가 탈퇴하면 닫는다.
	 */
	default List<CompanyAffiliationRequest> lockOpenByCompanyIdAndRequester(UUID companyId, UUID requesterUserId) {
		return findForUpdateByCompanyIdAndRequesterUserIdAndStatusInOrderById(companyId, requesterUserId,
			OPEN_STATUSES);
	}

	List<CompanyAffiliationRequest> findByRequesterUserIdAndStatusInOrderByIdDesc(UUID requesterUserId,
		Collection<Status> statuses);

	/**
	 * 그 사용자가 낸 모든 기업의 진행 중 요청, 최근순(GET /users/me). ID가 시간순(UUID v7)이라 ID 역순이 최신이다.
	 */
	default List<CompanyAffiliationRequest> findOpenByRequester(UUID requesterUserId) {
		return findByRequesterUserIdAndStatusInOrderByIdDesc(requesterUserId, OPEN_STATUSES);
	}

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	List<CompanyAffiliationRequest> findForUpdateByCompanyIdAndPreviousAdminUserIdAndRequestTypeAndStatusInOrderById(
		UUID companyId, UUID previousAdminUserId, RequestType requestType, Collection<Status> statuses);

	/**
	 * 그 관리자를 상대로 낸 진행 중 관리자 이의제기를 잠가 읽는다. 그 사용자가 관리자가 아니게 되면 닫는다.
	 */
	default List<CompanyAffiliationRequest> lockOpenAdminClaimsAgainst(UUID companyId, UUID adminUserId) {
		return findForUpdateByCompanyIdAndPreviousAdminUserIdAndRequestTypeAndStatusInOrderById(companyId, adminUserId,
			RequestType.ADMIN_CLAIM, OPEN_STATUSES);
	}

	Optional<CompanyAffiliationRequest> findFirstByCompanyIdAndRequesterUserIdAndRequestTypeAndStatusIn(
		UUID companyId, UUID requesterUserId, RequestType requestType, Collection<Status> statuses);

	/**
	 * 그 사용자의 진행 중 소속 확인 요청(관리자 이의제기 제외). 종류마다 진행 중 요청은 1건이다(uqx_affiliation_open).
	 */
	default Optional<CompanyAffiliationRequest> findOpenAffiliation(UUID companyId, UUID requesterUserId) {
		return findFirstByCompanyIdAndRequesterUserIdAndRequestTypeAndStatusIn(companyId, requesterUserId,
			RequestType.AFFILIATION, OPEN_STATUSES);
	}

	/**
	 * 그 사용자의 진행 중 관리자 이의제기(종류마다 진행 중 요청은 1건).
	 */
	default Optional<CompanyAffiliationRequest> findOpenAdminClaim(UUID companyId, UUID requesterUserId) {
		return findFirstByCompanyIdAndRequesterUserIdAndRequestTypeAndStatusIn(companyId, requesterUserId,
			RequestType.ADMIN_CLAIM, OPEN_STATUSES);
	}

	/**
	 * 제출 기한이 지난 진행 중 요청(만료 작업). 서류 제출 대기는 생긴 때, 재제출 요청은 운영자가 요청한 때(없으면 생긴 때) 기준.
	 */
	@Query("""
		select r.id from CompanyAffiliationRequest r
		where (r.status = a509.sai42.company.affiliation.AffiliationEnums.Status.DOCUMENTS_REQUIRED
		       and r.createdAt < :documentsRequiredBefore)
		   or (r.status = a509.sai42.company.affiliation.AffiliationEnums.Status.RESUBMISSION_REQUIRED
		       and coalesce(r.reviewedAt, r.createdAt) < :resubmissionRequestedBefore)
		order by r.id
		""")
	List<UUID> findOverdueIds(@Param("documentsRequiredBefore") Instant documentsRequiredBefore,
		@Param("resubmissionRequestedBefore") Instant resubmissionRequestedBefore, Limit limit);

	/**
	 * 신청자의 가장 최근 소속 확인 요청(가입 결과 재구성용). ID가 시간순(UUID v7)이라 ID 역순이 최신이다.
	 */
	Optional<CompanyAffiliationRequest> findFirstByCompanyIdAndRequesterUserIdOrderByIdDesc(UUID companyId,
		UUID requesterUserId);

	/**
	 * 기업의 확인된 도메인(가장 최근 승인). 이후 가입자의 이메일 도메인과 비교하는 참고값(domainVerified)이다.
	 * <ul>
	 *   <li>자동 확인 승인: 이메일과 일치한 홈페이지 등록 도메인</li>
	 *   <li>운영자 승인: 승인한 관리자의 회사 메일 등록 도메인(verification_basis_json.operatorApproval.confirmedDomain,
	 *       무료 메일·플랫폼 도메인이면 남기지 않음)</li>
	 * </ul>
	 */
	@Query(nativeQuery = true, value = """
		SELECT CASE WHEN r.method = 'AUTO' THEN r.homepage_domain
		            ELSE r.verification_basis_json -> 'operatorApproval' ->> 'confirmedDomain' END
		FROM company_affiliation_requests r
		WHERE r.company_id = :companyId AND r.status = 'APPROVED'
		  AND ((r.method = 'AUTO' AND r.domain_matched)
		    OR (r.method = 'MANUAL' AND r.verification_basis_json -> 'operatorApproval' ->> 'confirmedDomain' IS NOT NULL))
		ORDER BY r.id DESC
		LIMIT 1
		""")
	Optional<String> findConfirmedDomain(@Param("companyId") UUID companyId);
}
