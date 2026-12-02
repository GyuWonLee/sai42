package a509.sai42.company.affiliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 운영자 승인으로 관리자 후보를 최초 관리자로 확정(API 6.17, 4.1). 서류는 실제 제출 API로 올린다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class AffiliationApprovalServiceTest {

	@Autowired
	AffiliationApprovalService approvals;

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	CompanyAffiliationRequestRepository affiliationRequests;

	@Autowired
	FileStorage fileStorage;

	@Autowired
	AutoAffiliationVerifier verifier;

	@Autowired
	ProfileFinalizer profileFinalizer;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID operatorId;
	private UUID companyId;
	private UUID candidateId;
	private UUID verificationId;

	@BeforeEach
	void setUp() throws Exception {
		operatorId = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operatorId);
		companyId = createCompany();
		candidateId = createUser("candidate");
		verificationId = registerCandidate(candidateId);
		submitDocuments(candidateId, verificationId);
	}

	@Test
	void 승인하면_후보가_같은_연결_행에서_최초_관리자가_되고_서류를_파기한다() {
		UUID memberRow = activeMemberRow(candidateId);
		List<String> keys = storedKeys(verificationId);

		AffiliationVerificationView approved = approvals.approve(operatorId, verificationId, version());

		assertThat(approved.status()).isEqualTo(AffiliationEnums.Status.APPROVED);
		assertThat(approved.reviewedAt()).isNotNull();
		Map<String, Object> member = jdbc.queryForMap("""
			SELECT id, company_role, connection_status, joined_at FROM company_members
			WHERE user_id = ? AND ended_at IS NULL
			""", candidateId);
		assertThat(member).containsEntry("id", memberRow).containsEntry("company_role", "ADMIN")
			.containsEntry("connection_status", "CONNECTED");
		assertThat(member.get("joined_at")).isNotNull();
		Map<String, Object> request = jdbc.queryForMap("""
			SELECT status, reviewer_user_id, closed_at, disposal_status FROM company_affiliation_requests WHERE id = ?
			""", verificationId);
		assertThat(request).containsEntry("status", "APPROVED").containsEntry("reviewer_user_id", operatorId)
			.containsEntry("disposal_status", "SUCCEEDED");
		assertThat(keys).hasSize(2).noneMatch(key -> fileStorage.exists(StorageArea.AFFILIATION_DOCUMENTS, key));
	}

	@Test
	void 다른_후보는_가입_승인_대기가_되고_진행_중_요청은_대체된다() throws Exception {
		UUID other = createUser("other");
		UUID otherRequest = registerCandidate(other);
		submitDocuments(other, otherRequest);

		approvals.approve(operatorId, verificationId, version());

		assertThat(jdbc.queryForMap("""
			SELECT company_role, connection_status FROM company_members WHERE user_id = ? AND ended_at IS NULL
			""", other)).containsEntry("company_role", "NONE").containsEntry("connection_status",
			"JOIN_APPROVAL_PENDING");
		assertThat(jdbc.queryForObject("""
			SELECT source FROM company_join_requests WHERE company_id = ? AND requester_user_id = ?
			""", String.class, companyId, other)).isEqualTo("ADMIN_CANDIDATE_CONVERTED");
		assertThat(statusOf(otherRequest)).isEqualTo("SUPERSEDED");
		// 대체된 요청의 서류는 파기 작업이 지운다
		assertThat(jdbc.queryForObject("SELECT disposal_status FROM company_affiliation_requests WHERE id = ?",
			String.class, otherRequest)).isEqualTo("PENDING");
	}

	@Test
	void 회사_메일로_승인되면_그_도메인이_기업의_확인_도메인이_된다() {
		approvals.approve(operatorId, verificationId, version());

		assertThat(jdbc.queryForObject("""
			SELECT verification_basis_json -> 'operatorApproval' ->> 'confirmedDomain'
			FROM company_affiliation_requests WHERE id = ?
			""", String.class, verificationId)).isEqualTo("sai42.co.kr");
		assertThat(affiliationRequests.findConfirmedDomain(companyId)).contains("sai42.co.kr");
		assertThat(jdbc.queryForObject("SELECT domain_verified FROM company_members WHERE user_id = ? AND ended_at IS NULL",
			Boolean.class, candidateId)).isTrue();
		// 이후 같은 회사 메일로 가입하는 사람은 도메인 확인으로 표시된다
		assertThat(verifier.sameRegistrableDomain("sample-658f30af@example.invalid",
			affiliationRequests.findConfirmedDomain(companyId).orElse(null))).isTrue();
	}

	@Test
	void 무료_메일로_승인되면_확인_도메인을_남기지_않는다() throws Exception {
		UUID freeMailCompany = createCompany();
		UUID freeMailUser = users.save(User.signUp("free-" + UUID.randomUUID() + "@gmail.com", "홍길동",
			"{bcrypt}not-used", Instant.now())).getId();
		UUID request = transactionTemplate.execute(status -> {
			membershipCommands.registerAdminCandidate(freeMailUser, freeMailCompany);
			return affiliationRequests.save(CompanyAffiliationRequest.documentsRequired(freeMailCompany, freeMailUser,
				new AutoVerification("01", null, null, null, "FREE_EMAIL", "{\"policyVersion\":\"test\"}", "test")))
				.getId();
		});
		submitDocuments(freeMailUser, request);

		approvals.approve(operatorId, request, versionOf(request));

		assertThat(jdbc.queryForObject("""
			SELECT verification_basis_json -> 'operatorApproval' ->> 'confirmedDomain'
			FROM company_affiliation_requests WHERE id = ?
			""", String.class, request)).isNull();
		assertThat(affiliationRequests.findConfirmedDomain(freeMailCompany)).isEmpty();
		assertThat(jdbc.queryForObject("SELECT domain_verified FROM company_members WHERE user_id = ? AND ended_at IS NULL",
			Boolean.class, freeMailUser)).isFalse();
	}

	@Test
	void 공개_프로필이_있던_기업은_승인과_함께_연결_회원용_프로필을_확정하고_재분석을_요청한다() {
		transactionTemplate.executeWithoutResult(status -> profileFinalizer.finalizeProfile(companyId, "PROFILE_SYNC"));
		assertThat(revisionCount("COMPANY_SHARED")).isZero();

		approvals.approve(operatorId, verificationId, version());

		assertThat(revisionCount("COMPANY_SHARED")).isEqualTo(1);
		assertThat(jdbc.queryForObject("""
			SELECT change_reason FROM company_profile_revisions
			WHERE company_id = ? AND data_basis = 'COMPANY_SHARED' AND profile_status = 'FINALIZED'
			""", String.class, companyId)).isEqualTo(ProfileFinalizer.FIRST_ADMIN_CONFIRMED);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_outbox_events WHERE company_id = ? AND data_basis = 'COMPANY_SHARED'
			""", Integer.class, companyId)).isEqualTo(1);
	}

	@Test
	void 후보_있는_기업에_자동_확인으로_가입해_관리자가_돼도_연결_회원용_프로필을_확정한다() {
		transactionTemplate.executeWithoutResult(status -> profileFinalizer.finalizeProfile(companyId, "PROFILE_SYNC"));
		UUID newcomer = createUser("newcomer");

		// 가입(CompanyOnboardingService)과 같은 최초 관리자 확정
		transactionTemplate.executeWithoutResult(status -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			membershipCommands.confirmFirstAdmin(newcomer, companyId, Instant.now());
		});

		assertThat(revisionCount("COMPANY_SHARED")).isEqualTo(1);
	}

	@Test
	void 공개_프로필이_아직_없는_기업은_다시_확정하지_않는다() {
		approvals.approve(operatorId, verificationId, version());

		assertThat(revisionCount("PUBLIC_ONLY")).isZero();
		assertThat(revisionCount("COMPANY_SHARED")).isZero();
	}

	private int revisionCount(String dataBasis) {
		return jdbc.queryForObject("""
			SELECT count(*) FROM company_profile_revisions
			WHERE company_id = ? AND data_basis = ? AND profile_status = 'FINALIZED'
			""", Integer.class, companyId, dataBasis);
	}

	@Test
	void 운영자가_아니면_403이고_없는_요청은_404다() {
		assertThatThrownBy(() -> approvals.approve(candidateId, verificationId, version()))
			.isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(CommonErrorCode.ROLE_NOT_ALLOWED);
		assertThatThrownBy(() -> approvals.approve(operatorId, IdGenerator.newId(), 0))
			.isInstanceOf(BusinessException.class).extracting("errorCode")
			.isEqualTo(CommonErrorCode.RESOURCE_NOT_FOUND);
		assertThat(statusOf(verificationId)).isEqualTo("OPERATOR_REVIEW_PENDING");
	}

	@Test
	void 화면에서_본_뒤_요청이_바뀌었으면_412다() {
		long seen = version();
		jdbc.update("UPDATE company_affiliation_requests SET version = version + 1 WHERE id = ?", verificationId);

		assertThatThrownBy(() -> approvals.approve(operatorId, verificationId, seen))
			.isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(CommonErrorCode.VERSION_CONFLICT);
	}

	@Test
	void 검토_대기가_아니거나_끝난_요청은_승인할_수_없다() {
		jdbc.update("""
			UPDATE company_affiliation_requests SET status = 'RESUBMISSION_REQUIRED', reviewed_at = now() WHERE id = ?
			""", verificationId);
		assertThatThrownBy(() -> approvals.approve(operatorId, verificationId, version()))
			.isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(CommonErrorCode.STATE_CONFLICT);

		jdbc.update("""
			UPDATE company_affiliation_requests SET status = 'WITHDRAWN', closed_at = now(),
			       close_reason = 'REQUESTER_WITHDRAWN' WHERE id = ?
			""", verificationId);
		assertThatThrownBy(() -> approvals.approve(operatorId, verificationId, version()))
			.isInstanceOf(BusinessException.class).extracting("errorCode")
			.isEqualTo(AffiliationErrorCode.AFFILIATION_VERIFICATION_CLOSED);
	}

	@Test
	void 관리자_이의제기_요청은_이_처리로_승인하지_않는다() {
		jdbc.update("UPDATE company_affiliation_requests SET request_type = 'ADMIN_CLAIM' WHERE id = ?",
			verificationId);

		assertThatThrownBy(() -> approvals.approve(operatorId, verificationId, version()))
			.isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(CommonErrorCode.STATE_CONFLICT);
		assertThat(activeRole(candidateId)).isEqualTo("ADMIN_CANDIDATE");
	}

	@Test
	void 그사이_관리자가_생겼거나_신청자가_후보가_아니면_409다() {
		// 신청자가 후보가 아님(직접 연결을 끝냄). 앱 시계로 만든 created_at보다 앞서지 않게 DB 시계와 큰 쪽으로 끝낸다
		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'TEST' WHERE user_id = ?", candidateId);
		assertThatThrownBy(() -> approvals.approve(operatorId, verificationId, version()))
			.isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(CommonErrorCode.STATE_CONFLICT);

		// 관리자가 생겼지만 요청은 아직 진행 중으로 남아 있는 경우
		UUID admin = createUser("admin");
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, domain_verified,
			                             joined_at)
			VALUES (?, ?, ?, 'ADMIN', 'CONNECTED', true, now())
			""", IdGenerator.newId(), admin, companyId);
		assertThatThrownBy(() -> approvals.approve(operatorId, verificationId, version()))
			.isInstanceOf(BusinessException.class).extracting("errorCode").isEqualTo(CommonErrorCode.STATE_CONFLICT);
		assertThat(statusOf(verificationId)).isEqualTo("OPERATOR_REVIEW_PENDING");
	}

	@Test
	void 같은_기업의_두_후보를_동시에_승인해도_관리자는_한_명이다() throws Exception {
		UUID other = createUser("other");
		UUID otherRequest = registerCandidate(other);
		submitDocuments(other, otherRequest);
		long firstVersion = version();
		long otherVersion = versionOf(otherRequest);

		CompletableFuture<Object> first = CompletableFuture.supplyAsync(() -> outcome(() ->
			approvals.approve(operatorId, verificationId, firstVersion)));
		CompletableFuture<Object> second = CompletableFuture.supplyAsync(() -> outcome(() ->
			approvals.approve(operatorId, otherRequest, otherVersion)));
		List<Object> outcomes = List.of(first.get(), second.get());

		assertThat(outcomes).filteredOn(AffiliationVerificationView.class::isInstance).hasSize(1);
		assertThat(outcomes).filteredOn(outcome -> outcome == AffiliationErrorCode.AFFILIATION_VERIFICATION_CLOSED)
			.hasSize(1);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_members WHERE company_id = ? AND company_role = 'ADMIN' AND ended_at IS NULL
			""", Integer.class, companyId)).isEqualTo(1);
	}

	// 성공하면 뷰, 업무 오류면 오류 코드
	private static Object outcome(Supplier<AffiliationVerificationView> call) {
		try {
			return call.get();
		} catch (BusinessException e) {
			return e.getErrorCode();
		}
	}

	private long version() {
		return versionOf(verificationId);
	}

	private long versionOf(UUID requestId) {
		return jdbc.queryForObject("SELECT version FROM company_affiliation_requests WHERE id = ?", Long.class,
			requestId);
	}

	private String statusOf(UUID requestId) {
		return jdbc.queryForObject("SELECT status FROM company_affiliation_requests WHERE id = ?", String.class,
			requestId);
	}

	private UUID activeMemberRow(UUID userId) {
		return jdbc.queryForObject("SELECT id FROM company_members WHERE user_id = ? AND ended_at IS NULL", UUID.class,
			userId);
	}

	private String activeRole(UUID userId) {
		return jdbc.queryForObject("SELECT company_role FROM company_members WHERE user_id = ? AND ended_at IS NULL",
			String.class, userId);
	}

	private List<String> storedKeys(UUID requestId) {
		return jdbc.queryForList("""
			SELECT f.storage_uri FROM company_file_objects f
			WHERE f.id IN (SELECT (item ->> 'storage_ref')::uuid
			               FROM company_affiliation_requests r, jsonb_array_elements(r.submitted_documents_json) item
			               WHERE r.id = ?)
			""", String.class, requestId).stream()
			.map(uri -> uri.substring(StorageArea.AFFILIATION_DOCUMENTS.prefix().length() + 1)).toList();
	}

	private void submitDocuments(UUID userId, UUID requestId) throws Exception {
		mockMvc.perform(multipart(AffiliationVerificationController.PATH + "/documents", requestId)
				.file(new MockMultipartFile("businessLicense", "a.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.file(new MockMultipartFile("employmentEvidence", "b.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.header(DevAuthenticationFilter.HEADER, userId.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID()))
			.andExpect(status().isAccepted());
	}

	private UUID registerCandidate(UUID userId) {
		return transactionTemplate.execute(status -> {
			membershipCommands.registerAdminCandidate(userId, companyId);
			return affiliationRequests.save(CompanyAffiliationRequest.documentsRequired(companyId, userId,
				new AutoVerification("01", "other.co.kr", AffiliationEnums.HomepageSource.FSC, false,
					"DOMAIN_MISMATCH", "{\"policyVersion\":\"test\"}", "test"))).getId();
		});
	}

	private UUID createUser(String prefix) {
		return users.save(User.signUp(prefix + "-" + UUID.randomUUID() + "@sai42.co.kr", "홍길동", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}
