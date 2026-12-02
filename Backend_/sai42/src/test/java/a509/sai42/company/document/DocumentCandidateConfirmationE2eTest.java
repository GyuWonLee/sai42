package a509.sai42.company.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.PerformanceRecord;
import a509.sai42.company.api.PerformanceRecord.CompletionStatus;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.profile.DbCompanyProfileQueryService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 문서 값 후보 확인(API 6.13). 확인 기록(079)·보완값(050 DOCUMENT_REVIEW)·확인 상태(077)·근거 확인 재분석 요청.
 */
@IntegrationTest
@AutoConfigureMockMvc
class DocumentCandidateConfirmationE2eTest {

	private static final String PATH = "/api/v1/companies/{companyId}/documents/{documentId}/extractions/{extractionId}"
		+ "/confirmation";

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	DbCompanyProfileQueryService profiles;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private UUID memberId;
	private UUID documentId;
	private UUID runId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		UUID adminId = createUser("관리자");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		memberId = connectMember("회원");
		documentId = insertDocument(companyId, memberId);
		runId = insertRun(documentId, 1, "SUCCEEDED");
		insertValue(runId, "cand-1", "PROJECT", "PROPOSED", Map.of("projectName", "\"스마트시티 구축\"",
			"client", "\"OO공사\"", "totalAmount", "300000000", "contractDate", "\"2025-01-02\"",
			"contractorName", "\"테스트기업\""));
		insertValue(runId, "cand-2", "CERTIFICATION", "PROPOSED", Map.of("certificationName", "\"ISO 9001\"",
			"issuer", "\"한국인증원\"", "certificationNo", "null"));
		insertValue(runId, "cand-3", "PROJECT", "PROPOSED", Map.of("projectName", "null", "client", "\"발주처\""));
		insertValue(runId, "cand-4", "PROJECT", "INVALID", Map.of("projectName", "\"거절된 후보\""));
	}

	private static PerformanceRecord record(List<PerformanceRecord> records, String title) {
		return records.stream().filter(r -> r.title().equals(title)).findFirst().orElseThrow();
	}

	private ResultActions confirm(String key, String body) throws Exception {
		return mockMvc.perform(put(PATH, companyId, documentId, runId)
			.header(DevAuthenticationFilter.HEADER, memberId.toString()).header("Idempotency-Key", key)
			.contentType(MediaType.APPLICATION_JSON).content(body));
	}

	private ResultActions detail() throws Exception {
		return mockMvc.perform(get("/api/v1/companies/{companyId}/documents/{documentId}", companyId, documentId)
			.header(DevAuthenticationFilter.HEADER, memberId.toString()));
	}

	// 078 필드 행. values는 AI 필드 이름 → JSON 값 글자
	private void insertValue(UUID run, String candidateId, String type, String proposalStatus,
		Map<String, String> values) {
		values.forEach((field, json) -> jdbc.update("""
			INSERT INTO company_document_extracted_values (id, company_document_extraction_run_id, field_code, item_order,
			    proposed_value_json, location_json, proposal_status, candidate_id)
			VALUES (?, ?, ?, ?, jsonb_build_object('value', ?::jsonb, 'candidateId', ?, 'candidateStatus', 'AI_DRAFT'),
			        '{}'::jsonb, ?, ?)
			""", IdGenerator.newId(), run, type + "." + field, Integer.parseInt(candidateId.substring(5)), json,
			candidateId, proposalStatus, candidateId + "." + field));
	}

	private UUID insertRun(UUID document, int attemptNo, String runStatus) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no,
			    content_version, file_hash, extraction_version, item_count)
			VALUES (?, ?, ?, ?, 1, 'hash', ?, ?)
			""", id, document, runStatus, attemptNo, attemptNo, "SUCCEEDED".equals(runStatus) ? 4 : null);
		return id;
	}

	private UUID insertDocument(UUID company, UUID uploader) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name,
			    uploaded_at, document_status)
			VALUES (?, ?, ?, 'PROJECT_EVIDENCE', '실적.pdf', now(), 'PROCESSED')
			""", id, company, uploader);
		return id;
	}

	private UUID connectMember(String name) {
		UUID userId = createUser(name);
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at, created_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now(), now() - interval '1 hour')
			""", IdGenerator.newId(), userId, companyId);
		return userId;
	}

	private UUID createUser(String name) {
		return users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", name, "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
    @Test
    void new_ai_response_is_preserved_through_confirmation_and_profile() throws Exception {
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        String projectName = null;
        for (String name : List.of("completed-date", "no-expiry")) {
            try (var in = getClass().getResourceAsStream("/ai/company-completion/"+name+"-postprocess-response.json")) {
                var result = mapper.readTree(in.readAllBytes());
                assertThat(result.path("versions").path("fieldSetVersion").asString()).isEqualTo("company-fields-local-0.2");
                assertThat(result.path("versions").path("promptVersion").asString()).isEqualTo("company-extract-ko-0.4-completion-validity1");
                assertThat(result.path("versions").path("transmissionPolicyVersion").asString()).isEqualTo("company-structured-ko-1.1");
                var candidate = result.path("candidates").get(0);
                assertThat(candidate.path("status").asString()).isEqualTo("AI_DRAFT");
                var values = new java.util.LinkedHashMap<String, String>();
                for (var entry : candidate.path("fields").properties()) {
                    if ("EXTRACTED".equals(entry.getValue().path("status").asString())) {
                        values.put(entry.getKey(), entry.getValue().path("value").toString());
                    }
                }
                if (name.equals("completed-date")) {
                    projectName = candidate.path("fields").path("projectName").path("value").asString();
                    insertValue(runId, "cand-5", "PROJECT", "PROPOSED", values);
                } else insertValue(runId, "cand-6", "CERTIFICATION", "PROPOSED", values);
            }
        }
        String title = projectName;
        assertThat(profiles.findPerformanceRecords(companyId, DataBasis.COMPANY_SHARED))
            .noneMatch(r -> title.equals(r.title()));
        confirm("key-ai352-new", """
            {"confirmationMode":"PARTIAL","decisions":[
              {"candidateId":"cand-5","decision":"ACCEPT"},
              {"candidateId":"cand-6","decision":"ACCEPT","certType":"ISO_9001"}]}
            """).andExpect(status().isOk());
        var completed = profiles.findPerformanceRecords(companyId, DataBasis.COMPANY_SHARED).stream()
            .filter(r -> title.equals(r.title())).findFirst().orElseThrow();
        assertThat(completed.completionStatus()).isEqualTo(CompletionStatus.COMPLETED);
        assertThat(completed.completedDate()).isEqualTo(LocalDate.of(2025, 8, 31));
        detail().andExpect(jsonPath("$.data.certifications[?(@.certType == 'ISO_9001')].noExpiry").value(true));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_supplements WHERE company_id=? AND value_json->>'noExpiry'='true'", Long.class, companyId)).isEqualTo(1L);
    }

}
