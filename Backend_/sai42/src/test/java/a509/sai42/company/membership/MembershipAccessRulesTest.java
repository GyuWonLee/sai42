package a509.sai42.company.membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.exception.ErrorCode;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.ConnectionStatus;
import a509.sai42.company.api.CurrentMembership;

class MembershipAccessRulesTest {

	private static final UUID USER = UUID.randomUUID();
	private static final UUID COMPANY = UUID.randomUUID();
	private static final UUID OTHER_COMPANY = UUID.randomUUID();

	private static final Optional<CurrentMembership> ADMIN = membership(CompanyRole.ADMIN, ConnectionStatus.CONNECTED);
	private static final Optional<CurrentMembership> MEMBER = membership(CompanyRole.MEMBER, ConnectionStatus.CONNECTED);
	private static final Optional<CurrentMembership> CANDIDATE =
		membership(CompanyRole.ADMIN_CANDIDATE, ConnectionStatus.AFFILIATION_REQUIRED);
	private static final Optional<CurrentMembership> REJECTED_CANDIDATE =
		membership(CompanyRole.ADMIN_CANDIDATE, ConnectionStatus.REJECTED);
	private static final Optional<CurrentMembership> PENDING =
		membership(CompanyRole.NONE, ConnectionStatus.JOIN_APPROVAL_PENDING);

	@Test
	void 공개_조회는_후보에게_PUBLIC_ONLY_회원에게_COMPANY_SHARED를_준다() {
		assertThat(MembershipAccessRules.requirePublicViewer(USER, COMPANY, ADMIN).dataBasis())
			.isEqualTo(DataBasis.COMPANY_SHARED);
		assertThat(MembershipAccessRules.requirePublicViewer(USER, COMPANY, MEMBER).dataBasis())
			.isEqualTo(DataBasis.COMPANY_SHARED);
		assertThat(MembershipAccessRules.requirePublicViewer(USER, COMPANY, CANDIDATE).dataBasis())
			.isEqualTo(DataBasis.PUBLIC_ONLY);
		// 소속 확인이 반려돼도 후보 역할은 유지되므로 공개 조회는 가능하다(API 4.1 규칙 2).
		assertThat(MembershipAccessRules.requirePublicViewer(USER, COMPANY, REJECTED_CANDIDATE).dataBasis())
			.isEqualTo(DataBasis.PUBLIC_ONLY);
	}

	@Test
	void 가입_승인_대기와_연결_없음은_공개_조회도_할_수_없다() {
		assertDenied(() -> MembershipAccessRules.requirePublicViewer(USER, COMPANY, PENDING),
			CommonErrorCode.COMPANY_ACCESS_DENIED);
		assertDenied(() -> MembershipAccessRules.requirePublicViewer(USER, COMPANY, Optional.empty()),
			CommonErrorCode.COMPANY_ACCESS_DENIED);
	}

	@Test
	void 기업_회원_기능은_회원과_관리자만_후보는_소속_확인이_필요하다() {
		assertThat(MembershipAccessRules.requireConnectedMember(USER, COMPANY, MEMBER).companyRole())
			.isEqualTo(CompanyRole.MEMBER);
		assertThat(MembershipAccessRules.requireConnectedMember(USER, COMPANY, ADMIN).companyRole())
			.isEqualTo(CompanyRole.ADMIN);
		assertDenied(() -> MembershipAccessRules.requireConnectedMember(USER, COMPANY, CANDIDATE),
			CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED);
		assertDenied(() -> MembershipAccessRules.requireConnectedMember(USER, COMPANY, PENDING),
			CommonErrorCode.COMPANY_ACCESS_DENIED);
	}

	@Test
	void 관리자_기능은_관리자만_회원은_ROLE_NOT_ALLOWED다() {
		assertThat(MembershipAccessRules.requireCompanyAdmin(USER, COMPANY, ADMIN).companyRole())
			.isEqualTo(CompanyRole.ADMIN);
		assertDenied(() -> MembershipAccessRules.requireCompanyAdmin(USER, COMPANY, MEMBER),
			CommonErrorCode.ROLE_NOT_ALLOWED);
		assertDenied(() -> MembershipAccessRules.requireCompanyAdmin(USER, COMPANY, CANDIDATE),
			CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED);
		assertDenied(() -> MembershipAccessRules.requireCompanyAdmin(USER, COMPANY, PENDING),
			CommonErrorCode.COMPANY_ACCESS_DENIED);
	}

	@Test
	void 요청_기업이_현재_연결_기업과_다르면_역할과_관계없이_거절한다() {
		assertDenied(() -> MembershipAccessRules.requirePublicViewer(USER, OTHER_COMPANY, ADMIN),
			CommonErrorCode.COMPANY_ACCESS_DENIED);
		assertDenied(() -> MembershipAccessRules.requireConnectedMember(USER, OTHER_COMPANY, ADMIN),
			CommonErrorCode.COMPANY_ACCESS_DENIED);
		assertDenied(() -> MembershipAccessRules.requireCompanyAdmin(USER, OTHER_COMPANY, ADMIN),
			CommonErrorCode.COMPANY_ACCESS_DENIED);
		// 다른 기업의 후보에게 "소속 확인 필요"를 알려 주지 않는다.
		assertDenied(() -> MembershipAccessRules.requireConnectedMember(USER, OTHER_COMPANY, CANDIDATE),
			CommonErrorCode.COMPANY_ACCESS_DENIED);
	}

	private static Optional<CurrentMembership> membership(CompanyRole role, ConnectionStatus status) {
		return Optional.of(new CurrentMembership(COMPANY, role, status));
	}

	private static void assertDenied(Runnable call, ErrorCode expected) {
		assertThatThrownBy(call::run)
			.isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(expected));
	}
}
