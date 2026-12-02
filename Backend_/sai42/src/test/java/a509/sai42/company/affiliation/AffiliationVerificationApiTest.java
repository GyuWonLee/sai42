package a509.sai42.company.affiliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 관리자 후보의 운영자 소속 확인 신청(API 명세 6.6): 상태 조회·철회·재신청. 후보·요청은 가입과 같은 방식으로 만든다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class AffiliationVerificationApiTest {

	private static final String PATH = AffiliationVerificationController.PATH;
	private static final String REAPPLY_PATH = AffiliationVerificationController.REAPPLY_PATH;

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
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private UUID candidateId;
	private UUID verificationId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		candidateId = createUser("candidate");
		verificationId = registerCandidate(candidateId, companyId);
	}

	// 상태 조회

	@Test
	void 신청자는_자기_요청의_상태와_자동_확인_실패_사유를_본다() throws Exception {
		as(candidateId, get(PATH, verificationId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.verificationId").value(verificationId.toString()))
			.andExpect(jsonPath("$.data.companyId").value(companyId.toString()))
			.andExpect(jsonPath("$.data.requestType").value("AFFILIATION"))
			.andExpect(jsonPath("$.data.method").value("AUTO"))
			.andExpect(jsonPath("$.data.status").value("DOCUMENTS_REQUIRED"))
			.andExpect(jsonPath("$.data.autoResultReason").value("DOMAIN_MISMATCH"))
			.andExpect(jsonPath("$.data.reason").doesNotExist())
			.andExpect(jsonPath("$.data.requiredDocumentTypes.length()").value(0))
			.andExpect(jsonPath("$.data.documents.length()").value(0))
			.andExpect(jsonPath("$.data.createdAt").isString())
			.andExpect(jsonPath("$.data.submittedAt").doesNotExist())
			.andExpect(jsonPath("$.data.closeReason").doesNotExist())
			.andExpect(jsonPath("$.data.version").isNumber());
	}

	@Test
	void 운영자의_재제출_요청_사유와_필요_서류_종류를_본다() throws Exception {
		jdbc.update("""
			UPDATE company_affiliation_requests
			SET status = 'RESUBMISSION_REQUIRED', submitted_at = now(), reviewed_at = now(),
			    rejection_reason = '재직 증빙의 발급일을 확인할 수 없습니다.',
			    verification_basis_json = verification_basis_json
			        || '{"resubmission":{"requiredDocumentTypes":["EMPLOYMENT_EVIDENCE"]}}'::jsonb,
			    submitted_documents_json = '[{"document_type":"BUSINESS_LICENSE","submission_no":1,
			        "submitted_at":"2026-11-07T01:02:03Z","storage_ref":"secret"}]'::jsonb
			WHERE id = ?
			""", verificationId);

		as(candidateId, get(PATH, verificationId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("RESUBMISSION_REQUIRED"))
			.andExpect(jsonPath("$.data.reason").value("재직 증빙의 발급일을 확인할 수 없습니다."))
			.andExpect(jsonPath("$.data.requiredDocumentTypes[0]").value("EMPLOYMENT_EVIDENCE"))
			.andExpect(jsonPath("$.data.documents.length()").value(1))
			.andExpect(jsonPath("$.data.documents[0].documentType").value("BUSINESS_LICENSE"))
			.andExpect(jsonPath("$.data.documents[0].submissionNo").value(1))
			.andExpect(jsonPath("$.data.documents[0].submittedAt").value("2026-11-07T01:02:03Z"))
			// 저장 위치는 신청자에게도 주지 않는다
			.andExpect(jsonPath("$.data.documents[0].storageRef").doesNotExist())
			.andExpect(jsonPath("$.data.documents[0].storage_ref").doesNotExist());
	}

	@Test
	void 남의_요청과_없는_요청은_404다() throws Exception {
		UUID other = createUser("other");

		as(other, get(PATH, verificationId))
			.andExpect(status().isNotFound())
			.andExpect(jsonPath("$.error.code").value("RESOURCE_NOT_FOUND"));
		as(candidateId, get(PATH, IdGenerator.newId()))
			.andExpect(status().isNotFound());
		as(other, delete(PATH, verificationId))
			.andExpect(status().isNotFound());
		assertThat(statusOf(verificationId)).isEqualTo("DOCUMENTS_REQUIRED");
	}

	// 철회

	@Test
	void 진행_중_요청을_철회하면_닫히고_후보는_다시_서류_제출이_필요하다() throws Exception {
		// 서류를 낸 뒤 검토를 기다리는 상태
		jdbc.update("""
			UPDATE company_affiliation_requests
			SET status = 'OPERATOR_REVIEW_PENDING', method = 'MANUAL', submitted_at = now(),
			    submitted_documents_json = '[{"document_type":"BUSINESS_LICENSE","submission_no":1}]'::jsonb
			WHERE id = ?
			""", verificationId);
		jdbc.update("UPDATE company_members SET connection_status = 'AFFILIATION_IN_PROGRESS' WHERE user_id = ?",
			candidateId);

		as(candidateId, delete(PATH, verificationId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("WITHDRAWN"))
			.andExpect(jsonPath("$.data.closedAt").isString())
			.andExpect(jsonPath("$.data.closeReason").value("REQUESTER_WITHDRAWN"));
		as(candidateId, get(PATH, verificationId))
			.andExpect(jsonPath("$.data.closeReason").value("REQUESTER_WITHDRAWN"));

		Map<String, Object> row = jdbc.queryForMap("""
			SELECT status, close_reason, closed_at, submitted_at, disposal_status
			FROM company_affiliation_requests WHERE id = ?
			""", verificationId);
		assertThat(row.get("status")).isEqualTo("WITHDRAWN");
		assertThat(row.get("close_reason")).isEqualTo("REQUESTER_WITHDRAWN");
		assertThat(row.get("submitted_at")).isNotNull();
		// 낸 서류는 철회 직후 파기한다(실제 파일 삭제는 AffiliationDocumentDisposalJobTest)
		assertThat(row.get("disposal_status")).isEqualTo("SUCCEEDED");
		assertThat(connectionStatus(candidateId)).isEqualTo("AFFILIATION_REQUIRED");
	}

	@Test
	void 서류를_내기_전에_철회하면_제출_시각은_비어_있고_파기할_서류도_없다() throws Exception {
		as(candidateId, delete(PATH, verificationId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("WITHDRAWN"));

		Map<String, Object> row = jdbc.queryForMap(
			"SELECT submitted_at, disposal_status FROM company_affiliation_requests WHERE id = ?", verificationId);
		assertThat(row.get("submitted_at")).isNull();
		assertThat(row.get("disposal_status")).isEqualTo("NOT_REQUIRED");
		assertThat(connectionStatus(candidateId)).isEqualTo("AFFILIATION_REQUIRED");
	}

	@Test
	void 종료된_요청은_철회할_수_없다() throws Exception {
		as(candidateId, delete(PATH, verificationId)).andExpect(status().isOk());

		as(candidateId, delete(PATH, verificationId))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_NOT_WITHDRAWABLE"));
	}

	@Test
	void 다른_사용자가_관리자로_확정돼_대체된_요청은_철회할_수_없다() throws Exception {
		UUID admin = createUser("admin");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(admin, companyId, Instant.now()));
		assertThat(statusOf(verificationId)).isEqualTo("SUPERSEDED");

		as(candidateId, delete(PATH, verificationId))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_NOT_WITHDRAWABLE"));
		// 가입 승인 대기로 바뀐 연결은 건드리지 않는다
		assertThat(connectionStatus(candidateId)).isEqualTo("JOIN_APPROVAL_PENDING");
	}

	// 재신청

	@Test
	void 철회한_뒤_재신청하면_운영자_확인용_새_요청이_생긴다() throws Exception {
		as(candidateId, delete(PATH, verificationId)).andExpect(status().isOk());

		String body = as(candidateId, post(REAPPLY_PATH, companyId))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.status").value("DOCUMENTS_REQUIRED"))
			.andExpect(jsonPath("$.data.method").value("MANUAL"))
			.andExpect(jsonPath("$.data.requestType").value("AFFILIATION"))
			.andExpect(jsonPath("$.data.autoResultReason").doesNotExist())
			.andReturn().getResponse().getContentAsString();

		UUID created = UUID.fromString(JsonPath.read(body, "$.data.verificationId"));
		assertThat(created).isNotEqualTo(verificationId);
		Map<String, Object> row = jdbc.queryForMap("""
			SELECT verification_basis_json ->> 'source' AS source,
			       verification_basis_json ->> 'previousRequestId' AS previous, verification_policy_version
			FROM company_affiliation_requests WHERE id = ?
			""", created);
		assertThat(row.get("source")).isEqualTo("REAPPLY");
		assertThat(row.get("previous")).isEqualTo(verificationId.toString());
		assertThat(row.get("verification_policy_version")).isNotNull();
		assertThat(connectionStatus(candidateId)).isEqualTo("AFFILIATION_REQUIRED");
	}

	@Test
	void 반려된_후보도_재신청할_수_있다() throws Exception {
		jdbc.update("""
			UPDATE company_affiliation_requests
			SET status = 'REJECTED', submitted_at = now(), reviewed_at = now(), closed_at = now(),
			    close_reason = 'OPERATOR_REJECTED', rejection_reason = '서류가 맞지 않습니다.'
			WHERE id = ?
			""", verificationId);
		jdbc.update("UPDATE company_members SET connection_status = 'REJECTED' WHERE user_id = ?", candidateId);

		as(candidateId, post(REAPPLY_PATH, companyId))
			.andExpect(status().isCreated())
			.andExpect(jsonPath("$.data.status").value("DOCUMENTS_REQUIRED"));
		assertThat(connectionStatus(candidateId)).isEqualTo("AFFILIATION_REQUIRED");
	}

	@Test
	void 진행_중_요청이_있으면_새로_만들지_않고_그_요청을_준다() throws Exception {
		as(candidateId, post(REAPPLY_PATH, companyId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.verificationId").value(verificationId.toString()));

		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_affiliation_requests WHERE company_id = ?",
			Integer.class, companyId)).isEqualTo(1);
	}

	@Test
	void 확인된_관리자가_있는_기업에는_재신청할_수_없다() throws Exception {
		UUID admin = createUser("admin");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(admin, companyId, Instant.now()));

		as(candidateId, post(REAPPLY_PATH, companyId))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
	}

	@Test
	void 이_기업의_관리자_후보가_아니면_재신청할_수_없다() throws Exception {
		UUID other = createUser("other");
		UUID otherCompany = createCompany();
		registerCandidate(other, otherCompany);

		as(other, post(REAPPLY_PATH, companyId))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("COMPANY_ACCESS_DENIED"));
		as(createUser("unlinked"), post(REAPPLY_PATH, companyId))
			.andExpect(status().isForbidden());
		as(candidateId, post(REAPPLY_PATH, IdGenerator.newId()))
			.andExpect(status().isNotFound());
	}

	// 가입 중 자동 확인에 실패한 관리자 후보와 그 요청(가입과 같은 순서)
	private UUID registerCandidate(UUID userId, UUID company) {
		return transactionTemplate.execute(status -> {
			membershipCommands.registerAdminCandidate(userId, company);
			return affiliationRequests.save(CompanyAffiliationRequest.documentsRequired(company, userId,
				new AutoVerification("01", "other.co.kr", AffiliationEnums.HomepageSource.FSC, false,
					"DOMAIN_MISMATCH", "{\"policyVersion\":\"test\"}", "test"))).getId();
		});
	}

	private String statusOf(UUID requestId) {
		return jdbc.queryForObject("SELECT status FROM company_affiliation_requests WHERE id = ?", String.class,
			requestId);
	}

	private String connectionStatus(UUID userId) {
		return jdbc.queryForObject(
			"SELECT connection_status FROM company_members WHERE user_id = ? AND ended_at IS NULL", String.class,
			userId);
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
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
