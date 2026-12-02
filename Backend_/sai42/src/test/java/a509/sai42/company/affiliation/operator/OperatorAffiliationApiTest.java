package a509.sai42.company.affiliation.operator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.AffiliationEnums;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 운영자 소속 확인 목록·상세·원본 보기(API 6.17, OPS-001). 서류는 실제 제출 API로 올린다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class OperatorAffiliationApiTest {

	private static final String PATH = OperatorAffiliationController.PATH;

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

	private UUID operatorId;
	private UUID otherOperatorId;
	private UUID companyId;
	private UUID candidateId;
	private UUID verificationId;
	private byte[] license;

	@BeforeEach
	void setUp() throws Exception {
		operatorId = createOperator();
		otherOperatorId = createOperator();
		companyId = createCompany();
		candidateId = createUser("kim");
		verificationId = registerCandidate(candidateId, companyId);
		license = ("%PDF-1.7 사업자등록증 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
		submitDocuments(candidateId, verificationId, license);
	}

	// 목록

	@Test
	void 목록은_검토_대기_요청을_가린_이메일과_함께_보여_준다() throws Exception {
		String body = as(operatorId, get(PATH).param("size", "100")).andExpect(status().isOk())
			.andReturn().getResponse().getContentAsString();

		List<String> ids = JsonPath.read(body, "$.data.items[*].verificationId");
		assertThat(ids).contains(verificationId.toString());
		String item = "$.data.items[?(@.verificationId == '" + verificationId + "')]";
		assertThat(JsonPath.<List<String>>read(body, item + ".requester.email").getFirst()).startsWith("k***@");
		assertThat(JsonPath.<List<String>>read(body, item + ".status")).containsExactly("OPERATOR_REVIEW_PENDING");
		assertThat(JsonPath.<List<String>>read(body, item + ".company.companyId"))
			.containsExactly(companyId.toString());
		assertThat(JsonPath.<List<List<String>>>read(body, item + ".latestDocumentTypes").getFirst())
			.containsExactly("BUSINESS_LICENSE", "EMPLOYMENT_EVIDENCE");
		assertThat(JsonPath.<List<String>>read(body, item + ".assignment")).containsExactly("UNASSIGNED");
		assertThat(body).doesNotContain("storage_ref").doesNotContain("affiliation-documents/");
		// 목록은 감사 이력을 남기지 않는다
		assertThat(auditCount(verificationId)).isZero();
	}

	@Test
	void 상태로_거르고_다음_페이지는_cursor로_이어_본다() throws Exception {
		UUID otherCompany = createCompany();
		UUID other = createUser("lee");
		UUID otherRequest = registerCandidate(other, otherCompany);
		submitDocuments(other, otherRequest, ("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));

		String first = as(operatorId, get(PATH).param("size", "1")).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.hasNext").value(true))
			.andReturn().getResponse().getContentAsString();
		String second = as(operatorId, get(PATH).param("size", "1")
				.param("cursor", JsonPath.<String>read(first, "$.data.nextCursor")))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<String>read(second, "$.data.items[0].verificationId"))
			.isGreaterThan(JsonPath.read(first, "$.data.items[0].verificationId"));

		String pending = as(operatorId, get(PATH).param("status", "DOCUMENTS_REQUIRED").param("size", "100"))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<List<String>>read(pending, "$.data.items[*].verificationId"))
			.doesNotContain(verificationId.toString());
	}

	@Test
	void 기업을_주면_상태와_상관없이_그_기업의_신청_이력을_최근순으로_반려_사유와_함께_보여_준다() throws Exception {
		transactionTemplate.executeWithoutResult(status -> affiliationRequests.findById(verificationId).orElseThrow()
			.reject(operatorId, Instant.now(), "사업자등록증이 흐립니다"));
		UUID newer = registerCandidate(createUser("park"), companyId);
		UUID otherCompanyRequest = registerCandidate(createUser("lee"), createCompany());

		String body = as(operatorId, get(PATH).param("companyId", companyId.toString()).param("size", "100"))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(JsonPath.<List<String>>read(body, "$.data.items[*].verificationId"))
			.containsExactly(newer.toString(), verificationId.toString())
			.doesNotContain(otherCompanyRequest.toString());
		assertThat(JsonPath.<String>read(body, "$.data.items[0].status")).isEqualTo("DOCUMENTS_REQUIRED");
		assertThat(JsonPath.<String>read(body, "$.data.items[0].createdAt")).isNotNull();
		assertThat(JsonPath.<Object>read(body, "$.data.items[0].closedAt")).isNull();
		assertThat(JsonPath.<String>read(body, "$.data.items[1].status")).isEqualTo("REJECTED");
		assertThat(JsonPath.<String>read(body, "$.data.items[1].reason")).isEqualTo("사업자등록증이 흐립니다");
		assertThat(JsonPath.<String>read(body, "$.data.items[1].closeReason")).isEqualTo("OPERATOR_REJECTED");
		assertThat(JsonPath.<String>read(body, "$.data.items[1].reviewedAt")).isNotNull();
		assertThat(JsonPath.<String>read(body, "$.data.items[1].closedAt")).isNotNull();
		// 목록은 감사 이력을 남기지 않는다
		assertThat(auditCount(verificationId)).isZero();

		// 최근순으로 다음 페이지를 잇는다
		String first = as(operatorId, get(PATH).param("companyId", companyId.toString()).param("size", "1"))
			.andExpect(jsonPath("$.data.items[0].verificationId").value(newer.toString()))
			.andExpect(jsonPath("$.data.hasNext").value(true))
			.andReturn().getResponse().getContentAsString();
		as(operatorId, get(PATH).param("companyId", companyId.toString()).param("size", "1")
				.param("cursor", JsonPath.<String>read(first, "$.data.nextCursor")))
			.andExpect(jsonPath("$.data.items[0].verificationId").value(verificationId.toString()))
			.andExpect(jsonPath("$.data.hasNext").value(false));

		// 상태를 주면 그 상태만(정렬은 그대로 최근순)
		as(operatorId, get(PATH).param("companyId", companyId.toString()).param("status", "REJECTED"))
			.andExpect(jsonPath("$.data.items.length()").value(1))
			.andExpect(jsonPath("$.data.items[0].verificationId").value(verificationId.toString()));
		// 기업을 주지 않으면 기본(검토 대기)이라 반려 건은 빠진다
		String pending = as(operatorId, get(PATH).param("size", "100")).andReturn().getResponse()
			.getContentAsString();
		assertThat(JsonPath.<List<String>>read(pending, "$.data.items[*].verificationId"))
			.doesNotContain(verificationId.toString(), newer.toString());
	}

	@Test
	void 운영자가_아니면_볼_수_없다() throws Exception {
		as(candidateId, get(PATH)).andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("ROLE_NOT_ALLOWED"));
		as(candidateId, get(PATH + "/{id}", verificationId)).andExpect(status().isForbidden());
		as(candidateId, get(PATH + "/{id}/documents/{documentId}/content", verificationId, documentId(0)))
			.andExpect(status().isForbidden());
	}

	// 상세

	@Test
	void 상세를_처음_연_운영자가_맡고_다른_운영자는_볼_수_없다() throws Exception {
		as(operatorId, get(PATH + "/{id}", verificationId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.assignment").value("ME"))
			.andExpect(jsonPath("$.data.status").value("OPERATOR_REVIEW_PENDING"))
			.andExpect(jsonPath("$.data.autoCheck.resultReason").value("DOMAIN_MISMATCH"))
			.andExpect(jsonPath("$.data.autoCheck.homepageDomain").value("other.co.kr"))
			.andExpect(jsonPath("$.data.autoCheck.homepageSource").value("FSC"))
			.andExpect(jsonPath("$.data.autoCheck.domainMatched").value(false))
			.andExpect(jsonPath("$.data.documents.length()").value(2))
			.andExpect(jsonPath("$.data.documents[0].documentType").value("BUSINESS_LICENSE"))
			.andExpect(jsonPath("$.data.documents[0].format").value("PDF"))
			.andExpect(jsonPath("$.data.documents[0].disposed").value(false))
			.andExpect(jsonPath("$.data.documentsDueAt").doesNotExist())
			.andExpect(jsonPath("$.data.version").isNumber());

		assertThat(jdbc.queryForObject("SELECT assigned_operator_id FROM company_affiliation_requests WHERE id = ?",
			UUID.class, verificationId)).isEqualTo(operatorId);
		assertThat(auditActions(verificationId)).containsExactly(OperatorAffiliationQueryService.VIEWED);
		as(otherOperatorId, get(PATH + "/{id}", verificationId))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		as(operatorId, get(PATH + "/{id}", IdGenerator.newId())).andExpect(status().isNotFound());
	}

	@Test
	void 끝난_요청은_배정_없이_기록으로_볼_수_있다() throws Exception {
		withdraw();

		as(otherOperatorId, get(PATH + "/{id}", verificationId))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("WITHDRAWN"))
			.andExpect(jsonPath("$.data.closeReason").value("REQUESTER_WITHDRAWN"))
			.andExpect(jsonPath("$.data.assignment").value("UNASSIGNED"))
			.andExpect(jsonPath("$.data.documents[0].disposed").value(true));
	}

	// 원본 보기

	@Test
	void 맡은_운영자는_서류_원본을_화면용으로_본다() throws Exception {
		as(operatorId, get(PATH + "/{id}/documents/{documentId}/content", verificationId, documentId(0)))
			.andExpect(status().isOk())
			.andExpect(header().string("Content-Type", "application/pdf"))
			.andExpect(header().string("Content-Disposition", startsWith("inline")))
			.andExpect(header().string("Content-Disposition",
				containsString("BUSINESS_LICENSE-1.pdf")))
			.andExpect(header().string("Cache-Control", containsString("no-store")))
			.andExpect(header().string("X-Content-Type-Options", "nosniff"))
			.andExpect(content().bytes(license));

		// 처음 연 사람이 맡는다
		assertThat(auditActions(verificationId)).containsExactly(OperatorAffiliationQueryService.DOCUMENT_VIEWED);
		as(otherOperatorId, get(PATH + "/{id}/documents/{documentId}/content", verificationId, documentId(0)))
			.andExpect(status().isConflict());
	}

	@Test
	void 끝난_요청과_파기된_서류_없는_서류는_볼_수_없다() throws Exception {
		jdbc.update("UPDATE company_file_objects SET storage_status = 'DELETED', deleted_at = now() WHERE id = ?",
			UUID.fromString(storageRef(1)));
		as(operatorId, get(PATH + "/{id}/documents/{documentId}/content", verificationId, documentId(1)))
			.andExpect(status().isNotFound());
		as(operatorId, get(PATH + "/{id}/documents/{documentId}/content", verificationId, IdGenerator.newId()))
			.andExpect(status().isNotFound());

		withdraw();
		as(operatorId, get(PATH + "/{id}/documents/{documentId}/content", verificationId, documentId(0)))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_CLOSED"));
	}

	private void withdraw() throws Exception {
		mockMvc.perform(delete("/api/v1/affiliation-verifications/{id}", verificationId)
			.header(DevAuthenticationFilter.HEADER, candidateId.toString())).andExpect(status().isOk());
	}

	private String documentId(int index) {
		return jdbc.queryForObject("""
			SELECT submitted_documents_json -> ? ->> 'document_id' FROM company_affiliation_requests WHERE id = ?
			""", String.class, index, verificationId);
	}

	private String storageRef(int index) {
		return jdbc.queryForObject("""
			SELECT submitted_documents_json -> ? ->> 'storage_ref' FROM company_affiliation_requests WHERE id = ?
			""", String.class, index, verificationId);
	}

	private int auditCount(UUID requestId) {
		return auditActions(requestId).size();
	}

	private List<String> auditActions(UUID requestId) {
		return jdbc.queryForList("""
			SELECT action_type FROM operator_audit_logs WHERE target_type = 'AFFILIATION_REQUEST' AND target_id = ?
			ORDER BY occurred_at
			""", String.class, requestId);
	}

	private void submitDocuments(UUID userId, UUID requestId, byte[] businessLicense) throws Exception {
		mockMvc.perform(multipart("/api/v1/affiliation-verifications/{id}/documents", requestId)
				.file(new MockMultipartFile("businessLicense", "a.pdf", "application/pdf", businessLicense))
				.file(new MockMultipartFile("employmentEvidence", "b.pdf", "application/pdf",
					("%PDF-1.7 재직 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.header(DevAuthenticationFilter.HEADER, userId.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID()))
			.andExpect(status().isAccepted());
	}

	private ResultActions as(UUID userId, MockHttpServletRequestBuilder request) throws Exception {
		return mockMvc.perform(request.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private UUID registerCandidate(UUID userId, UUID company) {
		return transactionTemplate.execute(status -> {
			membershipCommands.registerAdminCandidate(userId, company);
			return affiliationRequests.save(CompanyAffiliationRequest.documentsRequired(company, userId,
				new AutoVerification("01", "other.co.kr", AffiliationEnums.HomepageSource.FSC, false,
					"DOMAIN_MISMATCH", "{\"policyVersion\":\"test\"}", "test"))).getId();
		});
	}

	private UUID createOperator() {
		UUID id = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", id);
		return id;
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
