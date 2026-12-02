package a509.sai42.company.membership;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.exception.ErrorCode;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.ServiceRole;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 권한 확인 실제 구현: 계정 상태(043)와 현재 활성 연결(140)로 판정한다(API 명세 3.1·4.1).
 * test 프로필에서는 빈이 아니므로 저장소로 직접 만들어 검증한다.
 */
@IntegrationTest
class DbMembershipQueryServiceTest {

	@Autowired
	UserRepository users;

	@Autowired
	CompanyMemberRepository members;

	@Autowired
	CompanyRepository companies;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private DbMembershipQueryService service;
	private UUID companyId;

	@BeforeEach
	void setUp() {
		service = new DbMembershipQueryService(users, members);
		companyId = createCompany();
	}

	// 계정

	@Test
	void 계정이_없거나_정지_탈퇴면_401이다() {
		UUID suspended = createUser();
		UUID withdrawn = createUser();
		jdbc.update("UPDATE users SET account_status = 'SUSPENDED' WHERE id = ?", suspended);
		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", withdrawn);

		for (UUID userId : new UUID[] {UUID.randomUUID(), suspended, withdrawn}) {
			assertError(() -> service.requireAuthenticated(userId), CommonErrorCode.AUTHENTICATION_REQUIRED);
			assertError(() -> service.requirePublicViewer(userId, companyId), CommonErrorCode.AUTHENTICATION_REQUIRED);
		}
		assertThat(service.requireAuthenticated(createUser()).serviceRole()).isEqualTo(ServiceRole.USER);
	}

	@Test
	void 본인_리소스만_통과한다() {
		UUID owner = createUser();

		service.requireOwner(owner, owner);
		assertError(() -> service.requireOwner(owner, UUID.randomUUID()), CommonErrorCode.COMPANY_ACCESS_DENIED);
	}

	@Test
	void 운영자만_운영자_확인을_통과한다() {
		UUID user = createUser();
		UUID operator = createUser();
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operator);

		assertError(() -> service.requireOperator(user), CommonErrorCode.ROLE_NOT_ALLOWED);
		assertThat(service.requireOperator(operator).serviceRole()).isEqualTo(ServiceRole.OPERATOR);
	}

	// 기업 권한

	@Test
	void 연결이_없거나_다른_기업이거나_가입_승인_대기면_403이다() {
		UUID unlinked = createUser();
		UUID pending = createUser();
		save(CompanyMember.joinApprovalPending(pending, companyId, false));
		UUID otherAdmin = createUser();
		save(CompanyMember.firstAdmin(otherAdmin, createCompany(), Instant.now()));

		assertError(() -> service.requirePublicViewer(unlinked, companyId), CommonErrorCode.COMPANY_ACCESS_DENIED);
		assertError(() -> service.requirePublicViewer(pending, companyId), CommonErrorCode.COMPANY_ACCESS_DENIED);
		assertError(() -> service.requireConnectedMember(pending, companyId), CommonErrorCode.COMPANY_ACCESS_DENIED);
		assertError(() -> service.requireCompanyAdmin(otherAdmin, companyId), CommonErrorCode.COMPANY_ACCESS_DENIED);
	}

	@Test
	void 관리자_후보는_공개_조회만_PUBLIC_ONLY로_통과한다() {
		UUID candidate = createUser();
		save(CompanyMember.adminCandidate(candidate, companyId));

		assertThat(service.requirePublicViewer(candidate, companyId).dataBasis()).isEqualTo(DataBasis.PUBLIC_ONLY);
		assertError(() -> service.requireConnectedMember(candidate, companyId),
			CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED);
		assertError(() -> service.requireCompanyAdmin(candidate, companyId),
			CommonErrorCode.AFFILIATION_VERIFICATION_REQUIRED);
	}

	@Test
	void 회원은_관리자_기능만_ROLE_NOT_ALLOWED고_관리자는_모두_통과한다() {
		UUID member = createUser();
		insertMember(member, companyId);
		UUID admin = createUser();
		save(CompanyMember.firstAdmin(admin, companyId, Instant.now()));

		assertThat(service.requirePublicViewer(member, companyId).dataBasis()).isEqualTo(DataBasis.COMPANY_SHARED);
		assertThat(service.requireConnectedMember(member, companyId).companyRole()).isEqualTo(CompanyRole.MEMBER);
		assertError(() -> service.requireCompanyAdmin(member, companyId), CommonErrorCode.ROLE_NOT_ALLOWED);
		assertThat(service.requireCompanyAdmin(admin, companyId).companyRole()).isEqualTo(CompanyRole.ADMIN);
		assertThat(service.findCurrentMembership(admin).orElseThrow().companyId()).isEqualTo(companyId);
	}

	@Test
	void 종료된_연결은_현재_연결로_보지_않는다() {
		UUID ended = createUser();
		save(CompanyMember.adminCandidate(ended, companyId));
		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'TEST' WHERE user_id = ?", ended);

		assertThat(service.findCurrentMembership(ended)).isEmpty();
		assertError(() -> service.requirePublicViewer(ended, companyId), CommonErrorCode.COMPANY_ACCESS_DENIED);
	}

	// `analysis` 모듈 조회

	@Test
	void 활성_후보는_계정이_활성이고_연결이_살아_있을_때만이고_반려돼도_후보다() {
		UUID candidate = createUser();
		save(CompanyMember.adminCandidate(candidate, companyId));
		jdbc.update("UPDATE company_members SET connection_status = 'REJECTED' WHERE user_id = ?", candidate);
		assertThat(service.hasActiveAdminCandidate(companyId)).isTrue();

		jdbc.update("UPDATE users SET account_status = 'SUSPENDED' WHERE id = ?", candidate);
		assertThat(service.hasActiveAdminCandidate(companyId)).isFalse();

		UUID another = createUser();
		UUID otherCompany = createCompany();
		save(CompanyMember.adminCandidate(another, otherCompany));
		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'TEST' WHERE user_id = ?", another);
		assertThat(service.hasActiveAdminCandidate(otherCompany)).isFalse();
	}

	@Test
	void 분석_대상_기업은_근거_범위별로_중복_없이_활성_계정_기준이다() {
		UUID candidateCompany = createCompany();
		save(CompanyMember.adminCandidate(createUser(), candidateCompany));
		save(CompanyMember.adminCandidate(createUser(), candidateCompany));
		UUID sharedCompany = createCompany();
		save(CompanyMember.firstAdmin(createUser(), sharedCompany, Instant.now()));
		insertMember(createUser(), sharedCompany);
		UUID suspendedOnly = createCompany();
		UUID suspendedAdmin = createUser();
		save(CompanyMember.firstAdmin(suspendedAdmin, suspendedOnly, Instant.now()));
		jdbc.update("UPDATE users SET account_status = 'SUSPENDED' WHERE id = ?", suspendedAdmin);

		assertThat(service.findAnalysisTargetCompanyIds(DataBasis.PUBLIC_ONLY))
			.containsOnlyOnce(candidateCompany).doesNotContain(sharedCompany, suspendedOnly);
		assertThat(service.findAnalysisTargetCompanyIds(DataBasis.COMPANY_SHARED))
			.containsOnlyOnce(sharedCompany).doesNotContain(candidateCompany, suspendedOnly);
	}

	private UUID createUser() {
		return users.save(User.signUp("member-" + UUID.randomUUID() + "@sai42.co.kr", "홍길동", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}

	private void save(CompanyMember member) {
		transactionTemplate.executeWithoutResult(status -> members.save(member));
	}

	// 일반 회원 연결은 가입 승인에서 만든다. 여기서는 승인된 상태를 직접 넣는다.
	private void insertMember(UUID userId, UUID company) {
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', false, ?)
			""", IdGenerator.newId(), userId, company, Timestamp.from(Instant.now()));
	}

	private static void assertError(Runnable call, ErrorCode expected) {
		assertThatThrownBy(call::run)
			.isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(expected));
	}
}
