package a509.sai42.company.membership;

import java.util.Optional;
import java.util.UUID;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.CompanyAccess;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.CurrentMembership;
import a509.sai42.company.api.PublicViewerAccess;

/**
 * 기업 단위 권한 판단 규칙(API 명세 4.1·B-2). DB 조회 없이 "현재 활성 연결"만 보고 판단한다.
 * MembershipQueryService 구현(임시·실제 모두)은 사용자의 현재 연결을 읽어 이 규칙에 넘긴다.
 *
 * <p>요청 companyId가 사용자의 현재 연결 기업과 다르면 역할과 관계없이 거절한다.
 */
final class MembershipAccessRules {

	private MembershipAccessRules() {
	}

	/**
	 * 회원·관리자·관리자 후보. 후보는 PUBLIC_ONLY, 회원·관리자는 COMPANY_SHARED. 가입 승인 대기·연결 없음은 거절.
	 */
	static PublicViewerAccess requirePublicViewer(UUID userId, UUID companyId, Optional<CurrentMembership> membership) {
		CurrentMembership current = requireSameCompany(companyId, membership);
		if (current.isConnectedMember()) {
			return new PublicViewerAccess(userId, companyId, current.companyRole(), DataBasis.COMPANY_SHARED);
		}
		if (current.companyRole() == CompanyRole.ADMIN_CANDIDATE) {
			return new PublicViewerAccess(userId, companyId, CompanyRole.ADMIN_CANDIDATE, DataBasis.PUBLIC_ONLY);
		}
		throw new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED);
	}

	/**
	 * 연결된 회원·관리자. 같은 기업의 관리자 후보는 소속 확인이 필요하다고 알려 준다.
	 */
	static CompanyAccess requireConnectedMember(UUID userId, UUID companyId, Optional<CurrentMembership> membership) {
		CurrentMembership current = requireSameCompany(companyId, membership);
		if (current.isConnectedMember()) {
			return new CompanyAccess(userId, companyId, current.companyRole());
		}
		throw deniedFor(current);
	}

	/**
	 * 연결된 관리자. 같은 기업 일반 회원은 ROLE_NOT_ALLOWED.
	 */
	static CompanyAccess requireCompanyAdmin(UUID userId, UUID companyId, Optional<CurrentMembership> membership) {
		CurrentMembership current = requireSameCompany(companyId, membership);
		if (current.isConnectedMember() && current.companyRole() == CompanyRole.ADMIN) {
			return new CompanyAccess(userId, companyId, CompanyRole.ADMIN);
		}
		if (current.isConnectedMember()) {
			throw new BusinessException(CommonErrorCode.ROLE_NOT_ALLOWED);
		}
		throw deniedFor(current);
	}

	private static CurrentMembership requireSameCompany(UUID companyId, Optional<CurrentMembership> membership) {
		return membership
			.filter(current -> current.companyId().equals(companyId))
			.orElseThrow(() -> new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED));
	}

	private static BusinessException deniedFor(CurrentMembership current) {
		if (current.companyRole() == CompanyRole.ADMIN_CANDIDATE) {
			return new BusinessException(CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED);
		}
		return new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED);
	}
}
