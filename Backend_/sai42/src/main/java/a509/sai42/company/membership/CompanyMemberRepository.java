package a509.sai42.company.membership;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import a509.sai42.company.api.CurrentMembership;

public interface CompanyMemberRepository extends JpaRepository<CompanyMember, UUID> {

	/**
	 * 사용자의 현재 활성 연결(uqx_members_one_active로 최대 1건).
	 */
	Optional<CompanyMember> findByUserIdAndEndedAtIsNull(UUID userId);

	/**
	 * 기업의 해당 사용자들 연결 이력(종료 포함). 가입 요청 목록의 도메인 확인 표시용.
	 */
	List<CompanyMember> findByCompanyIdAndUserIdIn(UUID companyId, Collection<UUID> userIds);

	/**
	 * 권한 판정용 현재 연결(값만 읽는 projection). 엔티티가 아니라서 같은 트랜잭션에서 다시 불러도 DB의 최신 값을 본다.
	 * 기업 행을 잠근 뒤 다시 확인할 때(그사이 내보내기·탈퇴·관리자 이전) 이 값으로 판정한다.
	 */
	@Query("""
		select new a509.sai42.company.api.CurrentMembership(m.companyId, m.companyRole, m.connectionStatus)
		from CompanyMember m where m.userId = :userId and m.endedAt is null
		""")
	Optional<CurrentMembership> findCurrentMembership(@Param("userId") UUID userId);

	/**
	 * 사용자의 활성 연결 기업 ID만 읽는다(엔티티를 올리지 않아, 기업 행을 잠근 뒤 연결을 새로 읽을 수 있다).
	 */
	@Query("select m.companyId from CompanyMember m where m.userId = :userId and m.endedAt is null")
	Optional<UUID> findActiveCompanyId(@Param("userId") UUID userId);

	/**
	 * 이 사용자 말고 계정이 활성인 연결 회원·관리자(CONNECTED)가 기업에 있는지(관리자 탈퇴 차단 조건).
	 * 연결 회원 조건은 findCompanyIdsWithConnectedMember와 같다.
	 */
	@Query("""
		select count(m) > 0 from CompanyMember m, a509.sai42.user.User u
		where u.id = m.userId and m.companyId = :companyId and m.userId <> :userId
		  and m.companyRole in (a509.sai42.company.api.CompanyRole.MEMBER, a509.sai42.company.api.CompanyRole.ADMIN)
		  and m.connectionStatus = a509.sai42.company.api.ConnectionStatus.CONNECTED and m.endedAt is null
		  and u.accountStatus = a509.sai42.user.AccountStatus.ACTIVE
		""")
	boolean existsOtherConnectedMember(@Param("companyId") UUID companyId, @Param("userId") UUID userId);

	/**
	 * 이 기업과 연결됐다가 끝난 적이 있는지(가입 재요청 허용 조건).
	 */
	boolean existsByCompanyIdAndUserIdAndEndedAtIsNotNull(UUID companyId, UUID userId);

	/**
	 * 사용자의 가장 최근에 끝난 연결(내 정보의 lastMembership).
	 */
	Optional<CompanyMember> findFirstByUserIdAndEndedAtIsNotNullOrderByEndedAtDesc(UUID userId);

	/**
	 * 기업에 현재 관리자가 있는지. 최초 관리자 확정 전에는 기업 행을 잠근 뒤 다시 확인한다.
	 */
	@Query("""
		select count(m) > 0 from CompanyMember m
		where m.companyId = :companyId and m.companyRole = a509.sai42.company.api.CompanyRole.ADMIN
		  and m.endedAt is null
		""")
	boolean existsCurrentAdmin(@Param("companyId") UUID companyId);

	/**
	 * 기업의 현재 관리자 사용자 ID(uqx_members_one_current_admin으로 최대 1명). 값만 읽어 같은 트랜잭션에서도 DB 최신 값을 본다.
	 */
	@Query("""
		select m.userId from CompanyMember m
		where m.companyId = :companyId and m.companyRole = a509.sai42.company.api.CompanyRole.ADMIN
		  and m.endedAt is null
		""")
	Optional<UUID> findCurrentAdminUserId(@Param("companyId") UUID companyId);

	/**
	 * 기업의 활성 관리자 후보(최초 관리자 확정 시 가입 승인 대기로 바꿀 대상).
	 */
	@Query("""
		select m from CompanyMember m
		where m.companyId = :companyId and m.companyRole = a509.sai42.company.api.CompanyRole.ADMIN_CANDIDATE
		  and m.endedAt is null
		order by m.id
		""")
	List<CompanyMember> findActiveCandidates(@Param("companyId") UUID companyId);

	/**
	 * 계정이 활성인 관리자 후보가 기업에 있는지(B-1). 소속 확인이 반려돼도 후보 역할을 유지하므로 connection_status는 보지 않는다.
	 */
	@Query("""
		select count(m) > 0 from CompanyMember m, a509.sai42.user.User u
		where u.id = m.userId and m.companyId = :companyId
		  and m.companyRole = a509.sai42.company.api.CompanyRole.ADMIN_CANDIDATE and m.endedAt is null
		  and u.accountStatus = a509.sai42.user.AccountStatus.ACTIVE
		""")
	boolean existsActiveCandidate(@Param("companyId") UUID companyId);

	/**
	 * PUBLIC_ONLY 분석 대상: 계정이 활성인 관리자 후보가 있는 기업.
	 */
	@Query("""
		select distinct m.companyId from CompanyMember m, a509.sai42.user.User u
		where u.id = m.userId
		  and m.companyRole = a509.sai42.company.api.CompanyRole.ADMIN_CANDIDATE and m.endedAt is null
		  and u.accountStatus = a509.sai42.user.AccountStatus.ACTIVE
		""")
	List<UUID> findCompanyIdsWithActiveCandidate();

	/**
	 * COMPANY_SHARED 분석 대상: 계정이 활성인 연결 회원·관리자(CONNECTED)가 있는 기업.
	 */
	@Query("""
		select distinct m.companyId from CompanyMember m, a509.sai42.user.User u
		where u.id = m.userId
		  and m.companyRole in (a509.sai42.company.api.CompanyRole.MEMBER, a509.sai42.company.api.CompanyRole.ADMIN)
		  and m.connectionStatus = a509.sai42.company.api.ConnectionStatus.CONNECTED and m.endedAt is null
		  and u.accountStatus = a509.sai42.user.AccountStatus.ACTIVE
		""")
	List<UUID> findCompanyIdsWithConnectedMember();
}
