package a509.sai42.company.membership;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.AuthenticatedUser;
import a509.sai42.company.api.CompanyAccess;
import a509.sai42.company.api.CurrentMembership;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.api.PublicViewerAccess;
import a509.sai42.company.api.ServiceRole;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 권한 확인 실제 구현(API 명세 3.1·4.1). 매 요청 RDB의 계정 상태(043)와 현재 활성 연결(140)로 판정하며,
 * 기업 단위 판정 규칙은 {@link MembershipAccessRules}를 따른다(임시 구현과 같은 규칙).
 *
 * <p>모든 메서드는 REQUIRED·readOnly이고 행 잠금을 잡지 않는다. local·test에서는 개발용 역할 헤더가 없을 때
 * {@link TemporaryMembershipQueryService}가 이 구현에 위임한다.
 */
@Service
@Transactional(readOnly = true)
public class DbMembershipQueryService implements MembershipQueryService {

	private final UserRepository users;
	private final CompanyMemberRepository members;

	public DbMembershipQueryService(UserRepository users, CompanyMemberRepository members) {
		this.users = users;
		this.members = members;
	}

	@Override
	public AuthenticatedUser requireAuthenticated(UUID userId) {
		User user = users.findById(userId)
			.filter(User::isActive)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.AUTHENTICATION_REQUIRED));
		return new AuthenticatedUser(user.getId(), user.getServiceRole());
	}

	@Override
	public void requireOwner(UUID userId, UUID ownerUserId) {
		requireAuthenticated(userId);
		if (!userId.equals(ownerUserId)) {
			throw new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED);
		}
	}

	@Override
	public PublicViewerAccess requirePublicViewer(UUID userId, UUID companyId) {
		requireAuthenticated(userId);
		return MembershipAccessRules.requirePublicViewer(userId, companyId, findCurrentMembership(userId));
	}

	@Override
	public CompanyAccess requireConnectedMember(UUID userId, UUID companyId) {
		requireAuthenticated(userId);
		return MembershipAccessRules.requireConnectedMember(userId, companyId, findCurrentMembership(userId));
	}

	@Override
	public CompanyAccess requireCompanyAdmin(UUID userId, UUID companyId) {
		requireAuthenticated(userId);
		return MembershipAccessRules.requireCompanyAdmin(userId, companyId, findCurrentMembership(userId));
	}

	@Override
	public AuthenticatedUser requireOperator(UUID userId) {
		AuthenticatedUser user = requireAuthenticated(userId);
		if (user.serviceRole() != ServiceRole.OPERATOR) {
			throw new BusinessException(CommonErrorCode.ROLE_NOT_ALLOWED);
		}
		return user;
	}

	@Override
	public Optional<CurrentMembership> findCurrentMembership(UUID userId) {
		return members.findCurrentMembership(userId);
	}

	@Override
	public boolean hasActiveAdminCandidate(UUID companyId) {
		return members.existsActiveCandidate(companyId);
	}

	@Override
	public List<UUID> findAnalysisTargetCompanyIds(DataBasis dataBasis) {
		return switch (dataBasis) {
			case PUBLIC_ONLY -> members.findCompanyIdsWithActiveCandidate();
			case COMPANY_SHARED -> members.findCompanyIdsWithConnectedMember();
		};
	}
}
