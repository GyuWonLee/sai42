package a509.sai42.company;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.affiliation.AffiliationEnums.HomepageSource;
import a509.sai42.company.affiliation.AffiliationEnums.Status;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.ConnectionStatus;
import a509.sai42.company.membership.CompanyJoinRequest;
import a509.sai42.company.membership.CompanyJoinRequestRepository;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import a509.sai42.company.membership.JoinRequestSource;
import a509.sai42.company.membership.JoinRequestStatus;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 가입·로그인이 쓰는 계정·기업·연결 엔티티 매핑과 저장소 쿼리를 확인한다.
 * 엔티티 매핑 자체는 컨텍스트 기동 시 ddl-auto=validate가 DB와 대조한다.
 */
@IntegrationTest
class CompanyAccountRepositoryTest {

	private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MICROS);

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	CompanyMemberRepository members;

	@Autowired
	CompanyJoinRequestRepository joinRequests;

	@Autowired
	CompanyAffiliationRequestRepository affiliations;

	@Autowired
	BusinessFieldRepository businessFields;

	@Autowired
	CompanyInterestFieldRepository interestFields;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	JdbcTemplate jdbc;

	// users

	@Test
	void 탈퇴하지_않은_계정만_이메일로_찾는다() {
		String email = uniqueEmail();
		User user = users.save(User.signUp(email, "홍길동", "{bcrypt}hash", NOW));

		User found = users.findNotWithdrawnByEmail(email).orElseThrow();
		assertThat(found.getEmailDomain()).isEqualTo("sai42.kr");
		assertThat(found.isActive()).isTrue();

		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", user.getId());
		assertThat(users.existsNotWithdrawnByEmail(email)).isFalse();
	}

	// companies

	@Test
	void 같은_사업자번호의_기업은_하나만_생긴다() {
		String brn = uniqueBrn();

		Integer first = transactionTemplate.execute(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "사이42"));
		Integer second = transactionTemplate.execute(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "사이42"));

		assertThat(first).isEqualTo(1);
		assertThat(second).isZero();
		Company company = companies.findByBusinessRegistrationNo(brn).orElseThrow();
		assertThat(company.getCompanyNameCache()).isEqualTo("사이42");
		assertThat(company.getCompanyStatus()).isEqualTo(CompanyStatus.UNKNOWN);
	}

	@Test
	void 동시에_같은_사업자번호로_만들어도_하나만_성공한다() {
		String brn = uniqueBrn();
		CountDownLatch start = new CountDownLatch(1);

		List<CompletableFuture<Integer>> futures = List.of(1, 2).stream()
			.map(i -> CompletableFuture.supplyAsync(() -> {
				await(start);
				return transactionTemplate.execute(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, null));
			}))
			.toList();
		start.countDown();

		int inserted = futures.stream().mapToInt(CompletableFuture::join).sum();
		assertThat(inserted).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM companies WHERE business_registration_no = ?",
			Integer.class, brn)).isEqualTo(1);
	}

	@Test
	void 기업_행_잠금은_다른_트랜잭션의_잠금을_막는다() throws Exception {
		UUID companyId = createCompany();
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);

		CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> transactionTemplate.executeWithoutResult(s -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			locked.countDown();
			await(release);
		}));
		assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

		try {
			assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(s -> {
				jdbc.execute("SET LOCAL lock_timeout = '200ms'");
				jdbc.queryForObject("SELECT id FROM companies WHERE id = ? FOR UPDATE", UUID.class, companyId);
			})).isInstanceOf(DataAccessException.class);
		} finally {
			release.countDown();
			holder.get(10, TimeUnit.SECONDS);
		}
	}

	@Test
	void 국세청_확인을_통과하면_기업을_활성으로_기록하고_버전이_오른다() {
		UUID companyId = createCompany();

		transactionTemplate.executeWithoutResult(s -> companies.findByIdForUpdate(companyId).orElseThrow()
			.markVerified(NOW));

		Company company = companies.findById(companyId).orElseThrow();
		assertThat(company.getCompanyStatus()).isEqualTo(CompanyStatus.ACTIVE);
		assertThat(company.getVerifiedAt()).isEqualTo(NOW);
		assertThat(company.getVersion()).isEqualTo(1);
	}

	// company_members

	@Test
	void 현재_관리자와_활성_후보와_사용자의_활성_연결을_찾는다() {
		UUID companyId = createCompany();
		UUID admin = createUser();
		UUID candidate = createUser();
		UUID pending = createUser();

		assertThat(members.existsCurrentAdmin(companyId)).isFalse();
		members.save(CompanyMember.adminCandidate(candidate, companyId));
		members.save(CompanyMember.firstAdmin(admin, companyId, NOW));
		members.save(CompanyMember.joinApprovalPending(pending, companyId, true));

		assertThat(members.existsCurrentAdmin(companyId)).isTrue();
		assertThat(members.findActiveCandidates(companyId)).extracting(CompanyMember::getUserId)
			.containsExactly(candidate);
		CompanyMember pendingMember = members.findByUserIdAndEndedAtIsNull(pending).orElseThrow();
		assertThat(pendingMember.getCompanyRole()).isEqualTo(CompanyRole.NONE);
		assertThat(pendingMember.getConnectionStatus()).isEqualTo(ConnectionStatus.JOIN_APPROVAL_PENDING);
		assertThat(pendingMember.isDomainVerified()).isTrue();
	}

	@Test
	void 관리자_후보를_가입_승인_대기로_바꾼다() {
		UUID companyId = createCompany();
		UUID candidate = createUser();
		UUID memberId = members.save(CompanyMember.adminCandidate(candidate, companyId)).getId();

		transactionTemplate.executeWithoutResult(s -> members.findById(memberId).orElseThrow()
			.convertCandidateToJoinApprovalPending());

		CompanyMember converted = members.findById(memberId).orElseThrow();
		assertThat(converted.getCompanyRole()).isEqualTo(CompanyRole.NONE);
		assertThat(converted.getConnectionStatus()).isEqualTo(ConnectionStatus.JOIN_APPROVAL_PENDING);
		assertThat(converted.getVersion()).isEqualTo(1);
		assertThatThrownBy(converted::convertCandidateToJoinApprovalPending).isInstanceOf(IllegalStateException.class);
	}

	// company_join_requests

	@Test
	void 가입_요청은_대기_상태로_만들어진다() {
		UUID companyId = createCompany();
		UUID requester = createUser();
		joinRequests.save(CompanyJoinRequest.pending(requester, companyId, JoinRequestSource.DIRECT, NOW));

		CompanyJoinRequest saved = joinRequests.findByCompanyIdAndRequesterUserIdAndRequestStatus(companyId, requester,
			JoinRequestStatus.PENDING).orElseThrow();
		assertThat(saved.getSource()).isEqualTo(JoinRequestSource.DIRECT);
		assertThat(saved.getRequestedAt()).isEqualTo(NOW);
	}

	// company_affiliation_requests

	@Test
	void 자동_확인_결과를_승인_또는_서류_필요로_저장하고_JSON을_보존한다() {
		UUID companyId = createCompany();
		String basis = "{\"policy\": \"etld1-v1\", \"sources\": [\"FSC\"]}";

		CompanyAffiliationRequest approved = affiliations.save(CompanyAffiliationRequest.autoApproved(companyId,
			createUser(), new AutoVerification("01", "sai42.kr", HomepageSource.FSC, true, "MATCHED", basis, "v1"),
			NOW));
		affiliations.save(CompanyAffiliationRequest.documentsRequired(companyId, createUser(),
			new AutoVerification("01", null, null, null, "HOMEPAGE_NOT_FOUND", "{}", "v1")));

		CompanyAffiliationRequest reloaded = affiliations.findById(approved.getId()).orElseThrow();
		assertThat(reloaded.getStatus()).isEqualTo(Status.APPROVED);
		assertThat(reloaded.getClosedAt()).isEqualTo(NOW);
		assertThat(reloaded.getHomepageSource()).isEqualTo(HomepageSource.FSC);
		assertThat(reloaded.getVerificationBasisJson()).contains("etld1-v1").contains("FSC");
		assertThat(affiliations.findOpenByCompanyId(companyId)).extracting(CompanyAffiliationRequest::getStatus)
			.containsExactly(Status.DOCUMENTS_REQUIRED);
	}

	@Test
	void 진행_중_소속_확인은_SUPERSEDED로_닫는다() {
		UUID companyId = createCompany();
		UUID requestId = affiliations.save(CompanyAffiliationRequest.documentsRequired(companyId, createUser(),
			new AutoVerification("01", null, null, null, "DOMAIN_MISMATCH", "{}", "v1"))).getId();

		transactionTemplate.executeWithoutResult(s -> affiliations.findById(requestId).orElseThrow()
			.supersede(NOW, "ADMIN_CONFIRMED"));

		assertThat(affiliations.findOpenByCompanyId(companyId)).isEmpty();
		assertThat(affiliations.findById(requestId).orElseThrow().getStatus()).isEqualTo(Status.SUPERSEDED);
	}

	// business_fields·company_interest_fields

	@Test
	void 관심_분야는_활성_코드만_찾고_기업에_연결한다() {
		List<BusinessField> fields = businessFields.findByFieldCodeInAndActiveTrue(
			List.of("TEST_AI", "TEST_INACTIVE", "NOT_EXISTS"));
		assertThat(fields).extracting(BusinessField::getFieldCode).containsExactly("TEST_AI");

		UUID companyId = createCompany();
		UUID selector = users.save(User.signUp(uniqueEmail(), "홍길동", "{bcrypt}hash", NOW)).getId();
		interestFields.save(new CompanyInterestField(companyId, fields.getFirst().getId(), selector, NOW));
		assertThat(interestFields.findByIdCompanyId(companyId)).singleElement()
			.satisfies(field -> {
				assertThat(field.getSelectedByUserId()).isEqualTo(selector);
				assertThat(field.getSelectedAt()).isEqualTo(NOW);
			});
	}

	@Test
	void 관심_분야_코드는_그룹과_세부_구분을_읽는다() {
		BusinessField group = businessFields.findByFieldCodeInAndActiveTrue(List.of("TEST_AI")).getFirst();
		BusinessField detail = businessFields.findByFieldCodeInAndActiveTrue(List.of("TEST_AI_VISION")).getFirst();
		BusinessField industry = businessFields.findByFieldCodeInAndActiveTrue(List.of("TEST_INDUSTRY")).getFirst();

		assertThat(group.isGroup()).isTrue();
		assertThat(detail.getParentFieldId()).isEqualTo(group.getId());
		assertThat(detail.getFieldKind()).isEqualTo(BusinessFieldKind.TECH);
		assertThat(industry.getFieldKind()).isEqualTo(BusinessFieldKind.INDUSTRY);
	}

	private UUID createCompany() {
		UUID id = IdGenerator.newId();
		transactionTemplate.executeWithoutResult(s -> companies.insertIfAbsent(id, uniqueBrn(), null));
		return id;
	}

	private UUID createUser() {
		return users.save(User.signUp(uniqueEmail(), "테스트", "{bcrypt}hash", NOW)).getId();
	}

	private static String uniqueEmail() {
		return "user-" + UUID.randomUUID() + "@sai42.kr";
	}

	private static String uniqueBrn() {
		return String.format("%010d", Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 10_000_000_000L));
	}

	private static void await(CountDownLatch latch) {
		try {
			if (!latch.await(10, TimeUnit.SECONDS)) {
				throw new IllegalStateException("대기 시간 초과");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}
}
