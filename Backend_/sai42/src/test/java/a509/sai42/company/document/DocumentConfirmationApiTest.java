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
class DocumentConfirmationApiTest {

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

	@Test
	void 맞다고_한_후보만_문서_확인_보완값으로_넣고_근거_확인_재분석을_요청한다() throws Exception {
		String body = """
			{"confirmationMode":"PARTIAL","decisions":[
			  {"candidateId":"cand-1","decision":"CORRECT","correctedValue":{"shareAmount":1000}},
			  {"candidateId":"cand-2","decision":"ACCEPT","certType":"ISO_9001"}]}
			""";
		String first = confirm("key-confirm-1", body).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.extractionId").value(runId.toString()))
			.andExpect(jsonPath("$.data.confirmationStatus").value("PARTIALLY_CONFIRMED"))
			.andExpect(jsonPath("$.data.createdProfileItemIds", hasSize(2)))
			.andExpect(jsonPath("$.warnings[0].code").value("REANALYSIS_PENDING"))
			.andReturn().getResponse().getContentAsString();
		String dispatch = JsonPath.read(first, "$.data.dispatchRequestId");
		List<String> created = JsonPath.read(first, "$.data.createdProfileItemIds");

		Map<String, Object> project = jdbc.queryForMap("""
			SELECT supplement_type, value_json->>'title' AS title, (value_json->>'amount')::bigint AS amount,
			       value_json->>'amountScope' AS amount_scope, (value_json->>'shareAmount')::bigint AS share_amount,
			       value_json->>'contractDate' AS contract_date, value_json->>'contractorName' AS contractor
			FROM user_supplements WHERE item_id = ?::uuid
			""", created.get(0));
		assertThat(project).containsEntry("supplement_type", "DOCUMENT_REVIEW").containsEntry("title", "스마트시티 구축")
			.containsEntry("amount", 300000000L).containsEntry("amount_scope", "TOTAL_CONTRACT")
			.containsEntry("share_amount", 1000L).containsEntry("contract_date", "2025-01-02")
			.containsEntry("contractor", "테스트기업");
		Map<String, Object> certification = jdbc.queryForMap("""
			SELECT scope_json->>'certType' AS cert_type, scope_json->>'itemKey' AS item_key,
			       value_json->>'name' AS name, value_json->>'issuer' AS issuer
			FROM user_supplements WHERE item_id = ?::uuid
			""", created.get(1));
		assertThat(certification).containsEntry("cert_type", "ISO_9001").containsEntry("item_key", created.get(1))
			.containsEntry("name", "ISO 9001").containsEntry("issuer", "한국인증원");
		// 확인 기록은 후보마다 1행이고 실제 저장한 값을 최종값으로 남긴다
		assertThat(jdbc.queryForList("""
			SELECT r.review_result || ':' || (r.final_value_json = s.value_json)
			FROM company_document_value_reviews r
			JOIN user_supplements s ON s.company_document_value_review_id = r.id
			JOIN company_document_extracted_values v ON v.id = r.company_document_extracted_value_id
			WHERE v.company_document_extraction_run_id = ? ORDER BY r.review_result
			""", String.class, runId)).containsExactly("ACCEPT:true", "CORRECT:true");
		assertThat(jdbc.queryForMap("""
			SELECT trigger_type, aggregate_type, aggregate_id, requested_by_user_id FROM company_outbox_events WHERE id = ?::uuid
			""", dispatch)).containsEntry("trigger_type", "COMPANY_EVIDENCE_CONFIRMED")
			.containsEntry("aggregate_type", "COMPANY_DOCUMENT").containsEntry("aggregate_id", documentId)
			.containsEntry("requested_by_user_id", memberId);
		detail().andExpect(jsonPath("$.data.extraction.confirmationStatus").value("PARTIALLY_CONFIRMED"))
			.andExpect(jsonPath("$.data.extraction.candidates[0].decision").value("CORRECT"))
			.andExpect(jsonPath("$.data.extraction.candidates[0].profileItemId").value(created.get(0)))
			.andExpect(jsonPath("$.data.extraction.candidates[2].decision").value(nullValue()));

		// 남은 후보를 아님으로 정하면 확인이 끝난다(AI가 거절한 후보는 셈에서 뺀다). 반영이 없으면 재분석도 없다
		confirm("key-confirm-2", """
			{"confirmationMode":"FINAL","decisions":[{"candidateId":"cand-3","decision":"REJECT"}]}
			""").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.confirmationStatus").value("CONFIRMED"))
			.andExpect(jsonPath("$.data.createdProfileItemIds", hasSize(0)))
			.andExpect(jsonPath("$.data.dispatchRequestId").value(nullValue()))
			.andExpect(jsonPath("$.warnings", hasSize(0)));
		// 같은 키 재전송은 새로 저장하지 않고 현재 상태와 처음 재분석 요청 ID를 돌려준다
		confirm("key-confirm-1", body).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.confirmationStatus").value("CONFIRMED"))
			.andExpect(jsonPath("$.data.createdProfileItemIds", hasSize(2)))
			.andExpect(jsonPath("$.data.dispatchRequestId").value(dispatch))
			.andExpect(jsonPath("$.warnings[0].code").value("REANALYSIS_PENDING"));
		// 재분석이 없던 확인(아님만)의 재전송은 재분석 요청 ID가 없다
		confirm("key-confirm-2", """
			{"confirmationMode":"FINAL","decisions":[{"candidateId":"cand-3","decision":"REJECT"}]}
			""").andExpect(status().isOk())
			.andExpect(jsonPath("$.data.dispatchRequestId").value(nullValue()))
			.andExpect(jsonPath("$.warnings", hasSize(0)));
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_document_value_reviews r
			JOIN company_document_extracted_values v ON v.id = r.company_document_extracted_value_id
			WHERE v.company_document_extraction_run_id = ?
			""", Long.class, runId)).isEqualTo(3L);
		assertThat(jdbc.queryForObject("""
			SELECT change_reason FROM company_profile_revisions
			WHERE company_id = ? AND data_basis = 'COMPANY_SHARED' ORDER BY revision_no DESC LIMIT 1
			""", String.class, companyId)).isEqualTo("DOCUMENT_REVIEW");
	}

	@Test
	void 나눠_확인하면_반영한_확인마다_재분석을_따로_요청하고_재전송은_각자_처음_요청을_돌려준다() throws Exception {
		String firstBody = """
			{"confirmationMode":"PARTIAL","decisions":[{"candidateId":"cand-1","decision":"ACCEPT"}]}
			""";
		String secondBody = """
			{"confirmationMode":"FINAL","decisions":[
			  {"candidateId":"cand-2","decision":"ACCEPT","certType":"ISO_9001"},
			  {"candidateId":"cand-3","decision":"REJECT"}]}
			""";
		String first = JsonPath.read(confirm("key-split-1", firstBody).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.confirmationStatus").value("PARTIALLY_CONFIRMED"))
			.andReturn().getResponse().getContentAsString(), "$.data.dispatchRequestId");
		String second = JsonPath.read(confirm("key-split-2", secondBody).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.confirmationStatus").value("CONFIRMED"))
			.andReturn().getResponse().getContentAsString(), "$.data.dispatchRequestId");

		assertThat(first).isNotNull().isNotEqualTo(second);
		assertThat(second).isNotNull();
		assertThat(jdbc.queryForList("""
			SELECT trigger_type FROM company_outbox_events
			WHERE aggregate_type = 'COMPANY_DOCUMENT' AND aggregate_id = ? AND id IN (?::uuid, ?::uuid)
			""", String.class, documentId, first, second))
			.containsExactly("COMPANY_EVIDENCE_CONFIRMED", "COMPANY_EVIDENCE_CONFIRMED");
		confirm("key-split-1", firstBody).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.dispatchRequestId").value(first));
		confirm("key-split-2", secondBody).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.dispatchRequestId").value(second));
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_outbox_events
			WHERE aggregate_type = 'COMPANY_DOCUMENT' AND aggregate_id = ? AND trigger_type = 'COMPANY_EVIDENCE_CONFIRMED'
			""", Long.class, documentId)).isEqualTo(2L);
	}

	@Test
	void 결정과_값이_틀리면_422이고_아무것도_저장하지_않는다() throws Exception {
		expectInvalid("""
			{"confirmationMode":"PARTIAL","decisions":[{"candidateId":"cand-9","decision":"REJECT"}]}
			""", "decisions[0].candidateId");
		// 제목을 못 읽은 실적은 고쳐서 맞음으로 제목을 채워야 한다
		expectInvalid("""
			{"confirmationMode":"PARTIAL","decisions":[{"candidateId":"cand-3","decision":"ACCEPT"}]}
			""", "decisions[0].value.title");
		expectInvalid("""
			{"confirmationMode":"PARTIAL","decisions":[{"candidateId":"cand-2","decision":"ACCEPT"}]}
			""", "decisions[0].certType");
		expectInvalid("""
			{"confirmationMode":"PARTIAL","decisions":[{"candidateId":"cand-1","decision":"CORRECT"}]}
			""", "decisions[0].correctedValue");
		expectInvalid("""
			{"confirmationMode":"PARTIAL","decisions":[
			  {"candidateId":"cand-1","decision":"CORRECT","correctedValue":{"budget":1,"contractDate":"2025-13-40"}}]}
			""", "decisions[0].correctedValue.budget");
		expectInvalid("""
			{"confirmationMode":"FINAL","decisions":[{"candidateId":"cand-1","decision":"REJECT"}]}
			""", "decisions");
		confirm("key-invalid-mode", """
			{"confirmationMode":"LATER","decisions":[{"candidateId":"cand-1","decision":"REJECT"}]}
			""").andExpect(status().isUnprocessableContent());
		assertThat(jdbc.queryForObject("SELECT count(*) FROM user_supplements WHERE company_id = ?", Long.class,
			companyId)).isZero();
		assertThat(jdbc.queryForObject("SELECT confirmation_status FROM company_document_extraction_runs WHERE id = ?",
			String.class, runId)).isEqualTo("PENDING");
	}

	@Test
	void 확인할_수_없는_후보와_시도는_막는다() throws Exception {
		String reject = """
			{"confirmationMode":"PARTIAL","decisions":[{"candidateId":"cand-1","decision":"REJECT"}]}
			""";
		// AI가 거절한 후보
		confirm("key-conflict-1", """
			{"confirmationMode":"PARTIAL","decisions":[{"candidateId":"cand-4","decision":"REJECT"}]}
			""").andExpect(status().isConflict()).andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		// 이미 정한 후보
		confirm("key-conflict-2", reject).andExpect(status().isOk());
		confirm("key-conflict-3", reject).andExpect(status().isConflict());
		// 다른 기업 문서, 키 없음
		mockMvc.perform(put(PATH, createCompany(), documentId, runId)
				.header(DevAuthenticationFilter.HEADER, memberId.toString()).header("Idempotency-Key", "key-other-co")
				.contentType(MediaType.APPLICATION_JSON).content(reject))
			.andExpect(status().isForbidden());
		mockMvc.perform(put(PATH, companyId, documentId, runId)
				.header(DevAuthenticationFilter.HEADER, memberId.toString())
				.contentType(MediaType.APPLICATION_JSON).content(reject))
			.andExpect(status().isBadRequest());
		mockMvc.perform(put(PATH, companyId, documentId, UUID.randomUUID())
				.header(DevAuthenticationFilter.HEADER, memberId.toString()).header("Idempotency-Key", "key-no-run")
				.contentType(MediaType.APPLICATION_JSON).content(reject))
			.andExpect(status().isNotFound());
		// 새 시도가 생기면 이전 시도는 확인할 수 없다
		insertRun(documentId, 2, "QUEUED");
		confirm("key-conflict-4", """
			{"confirmationMode":"PARTIAL","decisions":[{"candidateId":"cand-2","decision":"REJECT"}]}
			""").andExpect(status().isConflict());
	}

	private void expectInvalid(String body, String field) throws Exception {
		confirm("key-" + UUID.randomUUID(), body).andExpect(status().isUnprocessableContent())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value(field));
	}

	@Test
	void 확인한_수행_상태_완료일_무기한은_판정용_실적과_인증으로_들어간다() throws Exception {
		insertValue(runId, "cand-5", "PROJECT", "PROPOSED", Map.of("projectName", "\"완료 사업\"",
			"contractDate", "\"2024-02-01\"", "periodStart", "\"2024-02-05\"", "performanceStatus", "\"COMPLETED\"",
			"completedDate", "\"2024-11-30\""));
		// 계약만 확인된 실적은 진행 중으로 바꾸지 않고, 완료일이 읽혔어도 넣지 않는다
		insertValue(runId, "cand-6", "PROJECT", "PROPOSED", Map.of("projectName", "\"계약 사업\"",
			"performanceStatus", "\"CONTRACTED\"", "completedDate", "\"2025-03-01\""));
		insertValue(runId, "cand-7", "CERTIFICATION", "PROPOSED", Map.of("certificationName", "\"벤처기업 확인\"",
			"validFrom", "\"2025-01-01\"", "noExpiry", "true"));
		String body = """
			{"confirmationMode":"PARTIAL","decisions":[
			  {"candidateId":"cand-5","decision":"ACCEPT"},
			  {"candidateId":"cand-6","decision":"ACCEPT"},
			  {"candidateId":"cand-7","decision":"ACCEPT","certType":"VENTURE"}]}
			""";
		confirm("key-completion", body).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.createdProfileItemIds", hasSize(3)));

		List<PerformanceRecord> records = profiles.findPerformanceRecords(companyId, DataBasis.COMPANY_SHARED);
		PerformanceRecord completed = record(records, "완료 사업");
		assertThat(completed.contractDate()).isEqualTo(LocalDate.of(2024, 2, 1));
		assertThat(completed.completionStatus()).isEqualTo(CompletionStatus.COMPLETED);
		assertThat(completed.completedDate()).isEqualTo(LocalDate.of(2024, 11, 30));
		PerformanceRecord contracted = record(records, "계약 사업");
		assertThat(contracted.completionStatus()).isNull();
		assertThat(contracted.completedDate()).isNull();
		detail().andExpect(jsonPath("$.data.certifications[?(@.certType == 'VENTURE')].noExpiry").value(true))
			.andExpect(jsonPath("$.data.certifications[?(@.certType == 'VENTURE')].validity").value("VALID"));
	}

	@Test
	void 무기한과_유효기간_마지막_날이_함께_읽히면_입력_충돌로_422이고_고쳐서_확인할_수_있다() throws Exception {
		insertValue(runId, "cand-5", "CERTIFICATION", "PROPOSED", Map.of("certificationName", "\"벤처기업 확인\"",
			"validUntil", "\"2027-01-01\"", "noExpiry", "true"));

		confirm("key-conflict", """
			{"confirmationMode":"PARTIAL","decisions":[
			  {"candidateId":"cand-5","decision":"ACCEPT","certType":"VENTURE"}]}
			""").andExpect(status().isUnprocessableContent());
		confirm("key-conflict-fixed", """
			{"confirmationMode":"PARTIAL","decisions":[
			  {"candidateId":"cand-5","decision":"CORRECT","certType":"VENTURE","correctedValue":{"noExpiry":false}}]}
			""").andExpect(status().isOk());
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
}
