package a509.sai42.company.profile.supplement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyDocumentValidityQueryService;
import a509.sai42.company.api.DocumentValidity;
import a509.sai42.company.api.DocumentValidity.CertificationValidity;
import a509.sai42.company.api.DocumentValidity.Source;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * `notice` 모듈용 문서별 확인된 인증 유효기간·기업명 조회. 값은 실제 문서 값 확인(6.13)·직접 보완(6.11) API로 만든다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class DocumentValidityQueryTest {

	private static final String CONFIRM = "/api/v1/companies/{companyId}/documents/{documentId}/extractions/"
		+ "{extractionId}/confirmation";
	private static final String ITEM = "/api/v1/companies/{companyId}/profile-items/{itemId}";

	@Autowired
	CompanyDocumentValidityQueryService validities;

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
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private UUID memberId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		UUID adminId = createUser("관리자");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		memberId = createUser("회원");
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at, created_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now(), now() - interval '1 hour')
			""", IdGenerator.newId(), memberId, companyId);
	}

	@Test
	void 회원이_확인한_인증만_문서별로_주고_다른_기업과_삭제된_문서는_뺀다() throws Exception {
		// 인증 2건이 실린 인증서: 둘 다 맞음
		UUID twoCerts = insertDocument(companyId, "CERTIFICATE", "PROCESSED");
		UUID twoCertsRun = insertCertificationRun(twoCerts);
		confirm(twoCerts, twoCertsRun, """
			{"confirmationMode":"FINAL","decisions":[
			  {"candidateId":"cand-1","decision":"ACCEPT","certType":"ISO_9001"},
			  {"candidateId":"cand-2","decision":"ACCEPT","certType":"ISO_27001"}]}
			""");
		// AI 추출만 되고 확인 전
		UUID unconfirmed = insertDocument(companyId, "CERTIFICATE", "PROCESSED");
		insertCertificationRun(unconfirmed);
		// 회원이 아니라고 한 인증
		UUID rejected = insertDocument(companyId, "CERTIFICATE", "PROCESSED");
		UUID rejectedRun = insertCertificationRun(rejected);
		confirm(rejected, rejectedRun, """
			{"confirmationMode":"FINAL","decisions":[
			  {"candidateId":"cand-1","decision":"REJECT"},{"candidateId":"cand-2","decision":"REJECT"}]}
			""");
		// 인증서가 아닌 서류(추출 없음)
		UUID other = insertDocument(companyId, "FINANCIAL", "UPLOADED");
		UUID deleted = insertDocument(companyId, "CERTIFICATE", "DELETED");
		UUID otherCompany = insertDocument(createCompany(), "CERTIFICATE", "PROCESSED");

		List<DocumentValidity> result = validities.findConfirmed(companyId, List.of(unconfirmed, twoCerts, otherCompany,
			deleted, UUID.randomUUID(), rejected, other, twoCerts));

		// 입력 순서, 같은 ID는 한 번, 다른 기업·삭제·없는 문서는 빠진다
		assertThat(result).extracting(DocumentValidity::documentId)
			.containsExactly(unconfirmed, twoCerts, rejected, other);
		assertThat(result.get(0).certifications()).isEmpty();
		assertThat(result.get(2).certifications()).isEmpty();
		assertThat(result.get(3).certifications()).isEmpty();
		List<CertificationValidity> certs = result.get(1).certifications();
		assertThat(certs).extracting(CertificationValidity::certType).containsExactly("ISO_9001", "ISO_27001");
		assertThat(certs.get(0)).returns("ISO 9001", CertificationValidity::name)
			.returns(LocalDate.of(2024, 6, 1), CertificationValidity::validFrom)
			.returns(LocalDate.of(2027, 5, 31), CertificationValidity::validUntil)
			.returns("테스트기업", CertificationValidity::holderName)
			.returns(Source.DOCUMENT_REVIEW, CertificationValidity::source);
		assertThat(certs.get(0).itemId()).isNotNull();
		// 못 읽은 값은 null
		assertThat(certs.get(1)).returns("ISO 27001", CertificationValidity::name)
			.returns(null, CertificationValidity::validFrom).returns(null, CertificationValidity::holderName)
			.returns(LocalDate.of(2026, 1, 15), CertificationValidity::validUntil);
	}

	@Test
	void 확인_뒤_고친_값은_MEMBER_EDITED로_주고_지운_항목은_뺀다() throws Exception {
		UUID document = insertDocument(companyId, "CERTIFICATE", "PROCESSED");
		UUID run = insertCertificationRun(document);
		confirm(document, run, """
			{"confirmationMode":"FINAL","decisions":[
			  {"candidateId":"cand-1","decision":"ACCEPT","certType":"ISO_9001"},
			  {"candidateId":"cand-2","decision":"ACCEPT","certType":"ISO_27001"}]}
			""");
		List<CertificationValidity> before = validities.findConfirmed(companyId, List.of(document)).getFirst()
			.certifications();
		UUID edited = before.get(0).itemId();
		UUID removed = before.get(1).itemId();

		mockMvc.perform(patch(ITEM, companyId, edited).header(DevAuthenticationFilter.HEADER, memberId.toString())
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"itemVersion":1,"value":{"name":"ISO 9001","validUntil":"2028-12-31","holderName":"고친기업"}}
					"""))
			.andExpect(status().isOk());
		mockMvc.perform(delete(ITEM, companyId, removed).param("itemVersion", "1")
				.header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(status().isOk());

		List<CertificationValidity> after = validities.findConfirmed(companyId, List.of(document)).getFirst()
			.certifications();
		assertThat(after).singleElement()
			.returns(edited, CertificationValidity::itemId)
			.returns(LocalDate.of(2028, 12, 31), CertificationValidity::validUntil)
			.returns(null, CertificationValidity::validFrom)
			.returns("고친기업", CertificationValidity::holderName)
			.returns("ISO_9001", CertificationValidity::certType)
			.returns(Source.MEMBER_EDITED, CertificationValidity::source);
	}

	@Test
	void 빈_입력은_빈_결과이고_100개를_넘으면_예외다() {
		assertThat(validities.findConfirmed(companyId, List.of())).isEmpty();
		List<UUID> hundred = IntStream.range(0, 100).mapToObj(i -> UUID.randomUUID()).toList();
		assertThat(validities.findConfirmed(companyId, hundred)).isEmpty();
		List<UUID> tooMany = IntStream.range(0, 101).mapToObj(i -> UUID.randomUUID()).toList();
		assertThatThrownBy(() -> validities.findConfirmed(companyId, tooMany))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 형식이_잘못된_날짜는_그_값만_비우고_조회는_계속된다() throws Exception {
		UUID document = insertDocument(companyId, "CERTIFICATE", "PROCESSED");
		confirmBoth(document, insertCertificationRun(document));
		// 저장 검사를 거치지 않은 과거·다른 경로 값을 흉내 낸다
		jdbc.update("""
			UPDATE user_supplements SET value_json = jsonb_set(value_json, '{validUntil}', '"2027/05/31"')
			WHERE company_id = ? AND scope_json->>'certType' = 'ISO_9001'
			""", companyId);

		List<CertificationValidity> certs = validities.findConfirmed(companyId, List.of(document)).getFirst()
			.certifications();

		assertThat(certs).extracting(CertificationValidity::validUntil)
			.containsExactly(null, LocalDate.of(2026, 1, 15));
		assertThat(certs.getFirst().validFrom()).isEqualTo(LocalDate.of(2024, 6, 1));
		mockMvc.perform(get("/api/v1/companies/{companyId}/documents", companyId)
				.header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(status().isOk());
	}

	private void confirm(UUID document, UUID run, String body) throws Exception {
		mockMvc.perform(put(CONFIRM, companyId, document, run)
				.header(DevAuthenticationFilter.HEADER, memberId.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID())
				.contentType(MediaType.APPLICATION_JSON).content(body))
			.andExpect(status().isOk());
	}

	@Test
	void 자료함_목록과_상세는_오늘_기준_유효기간_상태를_보여_준다() throws Exception {
		LocalDate today = LocalDate.now(ZoneId.of("Asia/Seoul"));
		// 인증 2건 중 하나가 지남 → 문서는 가장 빨리 끝나는 것 기준으로 만료
		UUID mixed = insertDocument(companyId, "CERTIFICATE", "PROCESSED");
		confirmBoth(mixed, insertCertificationRun(mixed, today.plusYears(1).toString(),
			today.minusDays(3).toString()));
		UUID valid = insertDocument(companyId, "CERTIFICATE", "PROCESSED");
		confirmBoth(valid, insertCertificationRun(valid, today.plusYears(1).toString(), today.plusDays(3).toString()));
		UUID none = insertDocument(companyId, "FINANCIAL", "UPLOADED");

		String list = mockMvc.perform(get("/api/v1/companies/{companyId}/documents", companyId)
				.header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(field(list, none, "validity")).isEqualTo("UNKNOWN");
		assertThat(field(list, none, "validUntil")).isNull();
		assertThat(field(list, mixed, "validity")).isEqualTo("EXPIRED");
		assertThat(field(list, mixed, "validUntil")).isEqualTo(today.minusDays(3).toString());
		assertThat(field(list, valid, "validity")).isEqualTo("VALID");
		assertThat(field(list, valid, "validUntil")).isEqualTo(today.plusDays(3).toString());

		mockMvc.perform(get("/api/v1/companies/{companyId}/documents/{documentId}", companyId, mixed)
				.header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.validity").value("EXPIRED"))
			.andExpect(jsonPath("$.data.certifications", hasSize(2)))
			.andExpect(jsonPath("$.data.certifications[0].certType").value("ISO_9001"))
			.andExpect(jsonPath("$.data.certifications[0].validity").value("VALID"))
			.andExpect(jsonPath("$.data.certifications[0].holderName").value("테스트기업"))
			.andExpect(jsonPath("$.data.certifications[1].validity").value("EXPIRED"))
			.andExpect(jsonPath("$.data.certifications[1].validUntil").value(today.minusDays(3).toString()));
		mockMvc.perform(get("/api/v1/companies/{companyId}/documents/{documentId}", companyId, none)
				.header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(jsonPath("$.data.validity").value("UNKNOWN"))
			.andExpect(jsonPath("$.data.certifications", hasSize(0)));
	}

	@Test
	void 관리자_변경_재확인_보류_중인_인증은_빼고_문서에_보류를_표시한다() throws Exception {
		// 문서 보류: 그 문서에서 확인된 인증 하나만 항목 보류로 묶였다
		UUID heldDocument = insertDocument(companyId, "CERTIFICATE", "PROCESSED");
		confirmBoth(heldDocument, insertCertificationRun(heldDocument));
		// 항목 보류만: 문서 자체는 보류가 아니다
		UUID heldItemOnly = insertDocument(companyId, "CERTIFICATE", "PROCESSED");
		confirmBoth(heldItemOnly, insertCertificationRun(heldItemOnly));
		UUID free = insertDocument(companyId, "CERTIFICATE", "PROCESSED");
		confirmBoth(free, insertCertificationRun(free));
		List<CertificationValidity> heldCerts = validities.findConfirmed(companyId, List.of(heldDocument)).getFirst()
			.certifications();
		List<CertificationValidity> itemOnlyCerts = validities.findConfirmed(companyId, List.of(heldItemOnly))
			.getFirst().certifications();
		UUID request = insertAffiliationRequest();
		insertHold(request, "DOCUMENT", heldDocument, "PENDING");
		insertHold(request, "PROFILE_ITEM", heldCerts.get(0).itemId(), "PENDING");
		insertHold(request, "PROFILE_ITEM", itemOnlyCerts.get(0).itemId(), "PENDING");
		insertHold(request, "PROFILE_ITEM", itemOnlyCerts.get(1).itemId(), "PENDING");
		// 이미 유지로 정한 보류는 영향 없음
		insertHold(request, "DOCUMENT", free, "KEPT");

		List<DocumentValidity> result = validities.findConfirmed(companyId, List.of(heldDocument, heldItemOnly, free));

		assertThat(result).extracting(DocumentValidity::adminChangeReviewPending).containsExactly(true, true, false);
		assertThat(result.get(0).certifications()).extracting(CertificationValidity::certType)
			.containsExactly("ISO_27001");
		assertThat(result.get(1).certifications()).isEmpty();
		assertThat(result.get(2).certifications()).hasSize(2);

		String list = mockMvc.perform(get("/api/v1/companies/{companyId}/documents", companyId)
				.header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		assertThat(field(list, heldItemOnly, "adminChangeReviewPending")).isEqualTo(true);
		assertThat(field(list, heldItemOnly, "validity")).isEqualTo("UNKNOWN");
		assertThat(field(list, free, "adminChangeReviewPending")).isEqualTo(false);
		mockMvc.perform(get("/api/v1/companies/{companyId}/documents/{documentId}", companyId, heldDocument)
				.header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.adminChangeReviewPending").value(true))
			.andExpect(jsonPath("$.data.certifications", hasSize(1)))
			.andExpect(jsonPath("$.data.certifications[0].certType").value("ISO_27001"));
	}

	// 보류가 가리킬 관리자 이의제기(실제 인정 흐름은 AdminChangeReviewApiTest)
	private UUID insertAffiliationRequest() {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_affiliation_requests (id, company_id, requester_user_id, request_type, method, status,
			                                          homepage_source, verification_basis_json,
			                                          verification_policy_version, submitted_documents_json)
			VALUES (?, ?, ?, 'AFFILIATION', 'AUTO', 'DOCUMENTS_REQUIRED', 'G2B', '{}'::jsonb, 'v1', '[]'::jsonb)
			""", id, companyId, createUser("신청자"));
		return id;
	}

	private void insertHold(UUID request, String targetType, UUID targetId, String status) {
		boolean decided = !"PENDING".equals(status);
		jdbc.update("""
			INSERT INTO company_admin_change_reviews (id, company_id, affiliation_request_id, target_type, target_id,
			                                          previous_author_user_id, status, decided_by_user_id, decided_at)
			VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
			""", IdGenerator.newId(), companyId, request, targetType, targetId, memberId, status,
			decided ? memberId : null, decided ? Timestamp.from(Instant.now()) : null);
	}

	// 목록 응답에서 그 문서의 필드 값
	private static Object field(String body, UUID documentId, String name) {
		List<Object> values = JsonPath.read(body,
			"$.data.items[?(@.documentId == '" + documentId + "')]." + name);
		return values.getFirst();
	}

	private void confirmBoth(UUID document, UUID run) throws Exception {
		confirm(document, run, """
			{"confirmationMode":"FINAL","decisions":[
			  {"candidateId":"cand-1","decision":"ACCEPT","certType":"ISO_9001"},
			  {"candidateId":"cand-2","decision":"ACCEPT","certType":"ISO_27001"}]}
			""");
	}

	// 성공한 추출 시도 + 인증 후보 2건(cand-1은 값이 다 있고, cand-2는 시작일·기업명을 못 읽음)
	private UUID insertCertificationRun(UUID document) {
		return insertCertificationRun(document, "2027-05-31", "2026-01-15");
	}

	private UUID insertCertificationRun(UUID document, String firstValidUntil, String secondValidUntil) {
		UUID run = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no,
			    content_version, file_hash, extraction_version, item_count)
			VALUES (?, ?, 'SUCCEEDED', 1, 1, 'hash', 1, 2)
			""", run, document);
		insertValue(run, "cand-1", Map.of("certificationName", "\"ISO 9001\"", "issuer", "\"한국인증원\"",
			"validFrom", "\"2024-06-01\"", "validUntil", "\"" + firstValidUntil + "\"",
			"holderName", "\"테스트기업\""));
		insertValue(run, "cand-2", Map.of("certificationName", "\"ISO 27001\"",
			"validUntil", "\"" + secondValidUntil + "\""));
		return run;
	}

	// 078 필드 행. values는 AI 필드 이름 → JSON 값 글자(DocumentConfirmationApiTest와 같은 모양)
	private void insertValue(UUID run, String candidateId, Map<String, String> values) {
		values.forEach((field, json) -> jdbc.update("""
			INSERT INTO company_document_extracted_values (id, company_document_extraction_run_id, field_code, item_order,
			    proposed_value_json, location_json, proposal_status, candidate_id)
			VALUES (?, ?, ?, ?, jsonb_build_object('value', ?::jsonb, 'candidateId', ?, 'candidateStatus', 'AI_DRAFT'),
			        '{}'::jsonb, 'PROPOSED', ?)
			""", IdGenerator.newId(), run, "CERTIFICATION." + field, Integer.parseInt(candidateId.substring(5)), json,
			candidateId, candidateId + "." + field));
	}

	private UUID insertDocument(UUID company, String type, String documentStatus) {
		UUID id = IdGenerator.newId();
		boolean deleted = "DELETED".equals(documentStatus);
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name,
			    uploaded_at, document_status, deleted_at, deletion_reason)
			VALUES (?, ?, ?, ?, '인증서.pdf', now(), ?, ?, ?)
			""", id, company, memberId, type, documentStatus, deleted ? Timestamp.from(Instant.now()) : null,
			deleted ? "USER_DELETED" : null);
		return id;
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
