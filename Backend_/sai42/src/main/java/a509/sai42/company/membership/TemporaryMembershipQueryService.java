package a509.sai42.company.membership;

import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.AuthenticatedUser;
import a509.sai42.company.api.CompanyAccess;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.ConnectionStatus;
import a509.sai42.company.api.CurrentMembership;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.api.PublicViewerAccess;
import a509.sai42.company.api.ServiceRole;

/**
 * local·test 전용 개발용 역할 덮어쓰기. 요청에 X-Dev-Company-Role 헤더가 있으면 개발용 기업(sai42.dev-stub.company-id)에
 * 그 역할로 연결된 것처럼 판정하고, 헤더가 없으면 실제 구현({@link DbMembershipQueryService})에 그대로 위임한다.
 * 그래서 local에서 가입·로그인한 실제 사용자는 헤더 없이 실제 연결로 판정되고, `notice`·`analysis` 모듈은 헤더로 거절 경로를 시험할 수 있다.
 * dev·prod에는 이 빈이 없어 실제 구현만 쓴다.
 * <ul>
 *   <li>ADMIN, MEMBER: 연결된 관리자·회원</li>
 *   <li>ADMIN_CANDIDATE: 소속 확인 필요 관리자 후보(조회 전용, PUBLIC_ONLY)</li>
 *   <li>NONE: 가입 승인 대기</li>
 *   <li>UNLINKED: 기업 연결 없음</li>
 *   <li>OPERATOR: 기업 연결 없는 서비스 운영자(requireOperator 통과)</li>
 * </ul>
 * 헤더가 있을 때 다른 companyId는 실제 구현처럼 403으로 거절하고, 계정은 활성으로 본다(DB에 없는 테스트 사용자도 통과).
 */
@Service
@Primary
@Profile({"local", "test"})
public class TemporaryMembershipQueryService implements MembershipQueryService {

	public static final String ROLE_HEADER = "X-Dev-Company-Role";

	private final UUID devCompanyId;
	private final DbMembershipQueryService delegate;

	public TemporaryMembershipQueryService(@Value("${sai42.dev-stub.company-id}") UUID devCompanyId,
		DbMembershipQueryService delegate) {
		this.devCompanyId = devCompanyId;
		this.delegate = delegate;
	}

	@Override
	public AuthenticatedUser requireAuthenticated(UUID userId) {
		return requestedRole().isPresent() ? new AuthenticatedUser(userId, ServiceRole.USER)
			: delegate.requireAuthenticated(userId);
	}

	@Override
	public AuthenticatedUser requireOperator(UUID userId) {
		Optional<String> role = requestedRole();
		if (role.isEmpty()) {
			return delegate.requireOperator(userId);
		}
		if (!"OPERATOR".equals(role.get())) {
			throw new BusinessException(CommonErrorCode.ROLE_NOT_ALLOWED);
		}
		return new AuthenticatedUser(userId, ServiceRole.OPERATOR);
	}

	@Override
	public void requireOwner(UUID userId, UUID ownerUserId) {
		if (requestedRole().isEmpty()) {
			delegate.requireOwner(userId, ownerUserId);
			return;
		}
		if (!userId.equals(ownerUserId)) {
			throw new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED);
		}
	}

	@Override
	public PublicViewerAccess requirePublicViewer(UUID userId, UUID companyId) {
		return requestedRole().isPresent()
			? MembershipAccessRules.requirePublicViewer(userId, companyId, findCurrentMembership(userId))
			: delegate.requirePublicViewer(userId, companyId);
	}

	@Override
	public CompanyAccess requireConnectedMember(UUID userId, UUID companyId) {
		return requestedRole().isPresent()
			? MembershipAccessRules.requireConnectedMember(userId, companyId, findCurrentMembership(userId))
			: delegate.requireConnectedMember(userId, companyId);
	}

	@Override
	public CompanyAccess requireCompanyAdmin(UUID userId, UUID companyId) {
		return requestedRole().isPresent()
			? MembershipAccessRules.requireCompanyAdmin(userId, companyId, findCurrentMembership(userId))
			: delegate.requireCompanyAdmin(userId, companyId);
	}

	@Override
	public Optional<CurrentMembership> findCurrentMembership(UUID userId) {
		Optional<String> role = requestedRole();
		if (role.isEmpty()) {
			return delegate.findCurrentMembership(userId);
		}
		return switch (role.get()) {
			case "UNLINKED", "OPERATOR" -> Optional.empty();
			case "NONE" -> Optional.of(new CurrentMembership(devCompanyId, CompanyRole.NONE,
				ConnectionStatus.JOIN_APPROVAL_PENDING));
			case "ADMIN_CANDIDATE" -> Optional.of(new CurrentMembership(devCompanyId, CompanyRole.ADMIN_CANDIDATE,
				ConnectionStatus.AFFILIATION_REQUIRED));
			case "MEMBER" -> Optional.of(new CurrentMembership(devCompanyId, CompanyRole.MEMBER,
				ConnectionStatus.CONNECTED));
			case "ADMIN" -> Optional.of(new CurrentMembership(devCompanyId, CompanyRole.ADMIN,
				ConnectionStatus.CONNECTED));
			default -> throw new BusinessException(CommonErrorCode.INVALID_REQUEST,
				ROLE_HEADER + "는 ADMIN, MEMBER, ADMIN_CANDIDATE, NONE, UNLINKED, OPERATOR 중 하나여야 합니다.");
		};
	}

	// 요청 밖(스케줄러·재분석 대상 전개)에는 헤더가 없으므로 실제 데이터로 판단한다.
	@Override
	public boolean hasActiveAdminCandidate(UUID companyId) {
		return delegate.hasActiveAdminCandidate(companyId);
	}

	@Override
	public List<UUID> findAnalysisTargetCompanyIds(DataBasis dataBasis) {
		return delegate.findAnalysisTargetCompanyIds(dataBasis);
	}

	private static Optional<String> requestedRole() {
		RequestAttributes attributes = RequestContextHolder.getRequestAttributes();
		if (attributes instanceof ServletRequestAttributes servletAttributes) {
			String header = servletAttributes.getRequest().getHeader(ROLE_HEADER);
			if (header != null && !header.isBlank()) {
				return Optional.of(header.trim().toUpperCase(Locale.ROOT));
			}
		}
		return Optional.empty();
	}
}
