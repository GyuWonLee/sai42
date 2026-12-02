package a509.sai42.company.membership;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CompanyJoinRequestRepository extends JpaRepository<CompanyJoinRequest, UUID> {

	/**
	 * 기업의 상태별 가입 요청을 먼저 온 순서(ID 오름차순, UUID v7)로 afterId 다음부터 조회한다(keyset 페이지).
	 * requestedFrom 전에 온 요청은 뺀다(정리가 끝난 기업의 예전 요청).
	 */
	List<CompanyJoinRequest> findByCompanyIdAndRequestStatusAndIdGreaterThanAndRequestedAtGreaterThanEqualOrderByIdAsc(
		UUID companyId, JoinRequestStatus requestStatus, UUID afterId, Instant requestedFrom, Limit limit);

	/**
	 * 이 기업에 요청한 이력이 있는지(재요청 허용 조건, API 명세 6.4 "같은 기업에 다시 요청").
	 */
	boolean existsByCompanyIdAndRequesterUserId(UUID companyId, UUID requesterUserId);

	Optional<CompanyJoinRequest> findByCompanyIdAndRequesterUserIdAndRequestStatus(UUID companyId,
		UUID requesterUserId, JoinRequestStatus requestStatus);

	/**
	 * 요청자의 가장 최근 가입 요청(가입 결과 재구성용). ID가 시간순(UUID v7)이라 ID 역순이 최신이다.
	 */
	Optional<CompanyJoinRequest> findFirstByCompanyIdAndRequesterUserIdOrderByIdDesc(UUID companyId,
		UUID requesterUserId);
}
