package a509.sai42.company.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 자료 보관함 목록·상세·원본 보기. 업로드 API 전이라 문서 행(075·076)을 직접 넣는다(원본은 테스트 로컬 저장소).
 */
@IntegrationTest
@AutoConfigureMockMvc
class DocumentQueryApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/documents";
	private static final Instant BASE = Instant.parse("2026-11-01T00:00:00Z");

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

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	FileStorage fileStorage;

	private UUID companyId;
	private UUID adminId;
	private UUID memberId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		adminId = createUser("관리자");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		memberId = connectMember(companyId, "회원");
	}

	@Test
	void 최신_업로드순으로_보여주고_삭제된_문서는_뺀다() throws Exception {
		UUID older = insertDocument(memberId, "실적증명서_2024.pdf", null, "PROJECT_EVIDENCE", "PDF", 0);
		UUID newer = insertDocument(adminId, "사업자_인증.hwpx", "벤처 확인서", "CERTIFICATE", "HWPX", 1);
		UUID deleted = insertDocument(adminId, "지운 문서.pdf", null, "OTHER", "PDF", 2);
		jdbc.update("UPDATE company_documents SET document_status = 'DELETED', deleted_at = now(), "
			+ "deletion_reason = 'TEST' WHERE id = ?", deleted);

		list(memberId).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.items", hasSize(2)))
			.andExpect(jsonPath("$.data.items[0].documentId").value(newer.toString()))
			.andExpect(jsonPath("$.data.items[0].displayName").value("벤처 확인서"))
			.andExpect(jsonPath("$.data.items[0].fileFormat").value("HWPX"))
			.andExpect(jsonPath("$.data.items[0].uploadedBy.name").value("관리자"))
			// 변환기가 없어 HWPX는 화면에서 볼 수 없다
			.andExpect(jsonPath("$.data.items[0].view.status").value("NOT_SUPPORTED"))
			.andExpect(jsonPath("$.data.items[1].documentId").value(older.toString()))
			// 표시 이름이 없으면 원본 이름
			.andExpect(jsonPath("$.data.items[1].displayName").value("실적증명서_2024.pdf"))
			.andExpect(jsonPath("$.data.items[1].byteSize").value(1024))
			.andExpect(jsonPath("$.data.items[1].documentStatus").value("UPLOADED"))
			.andExpect(jsonPath("$.data.items[1].confirmationStatus").value(nullValue()))
			.andExpect(jsonPath("$.data.items[1].view.status").value("ORIGINAL"))
			.andExpect(jsonPath("$.data.hasNext").value(false));
	}

	@Test
	void 기업_연결_회원이면_누구나_관리할_수_있고_내가_올린_문서는_따로_표시한다() throws Exception {
		insertDocument(adminId, "관리자 문서.pdf", null, "OTHER", "PDF", 0);
		insertDocument(memberId, "회원 문서.pdf", null, "OTHER", "PDF", 1);
		UUID other = connectMember(companyId, "다른 회원");

		list(memberId).andExpect(jsonPath("$.data.items[0].uploadedByMe").value(true))
			.andExpect(jsonPath("$.data.items[0].canManage").value(true))
			.andExpect(jsonPath("$.data.items[1].uploadedByMe").value(false))
			.andExpect(jsonPath("$.data.items[1].canManage").value(true));
		list(other).andExpect(jsonPath("$.data.items", hasSize(2)))
			.andExpect(jsonPath("$.data.items[0].uploadedByMe").value(false))
			.andExpect(jsonPath("$.data.items[0].canManage").value(true))
			.andExpect(jsonPath("$.data.items[1].canManage").value(true));
	}

	@Test
	void 종류와_검색어로_거르고_커서로_다음_페이지를_읽는다() throws Exception {
		insertDocument(adminId, "재무제표_2025.pdf", null, "FINANCIAL", "PDF", 0);
		UUID second = insertDocument(adminId, "100%_달성 보고서.pdf", null, "PROJECT_EVIDENCE", "PDF", 1);
		UUID third = insertDocument(adminId, "포트폴리오.docx", "회사 소개", "PORTFOLIO", "DOCX", 2);

		list(adminId, "documentType", "FINANCIAL").andExpect(jsonPath("$.data.items", hasSize(1)))
			.andExpect(jsonPath("$.data.items[0].documentType").value("FINANCIAL"));
		// 표시 이름·원본 이름 모두 찾고, %는 글자로 찾는다
		list(adminId, "keyword", "회사").andExpect(jsonPath("$.data.items", hasSize(1)))
			.andExpect(jsonPath("$.data.items[0].documentId").value(third.toString()));
		list(adminId, "keyword", "100%").andExpect(jsonPath("$.data.items", hasSize(1)))
			.andExpect(jsonPath("$.data.items[0].documentId").value(second.toString()));

		JsonNode first = read(list(adminId, "size", "2"));
		assertThat(first.path("hasNext").asBoolean()).isTrue();
		list(adminId, "size", "2", "cursor", first.path("nextCursor").asString())
			.andExpect(jsonPath("$.data.items", hasSize(1)))
			.andExpect(jsonPath("$.data.items[0].documentType").value("FINANCIAL"))
			.andExpect(jsonPath("$.data.hasNext").value(false))
			.andExpect(jsonPath("$.data.nextCursor").value(nullValue()));
		list(adminId, "cursor", "bad").andExpect(status().isUnprocessableContent());
	}

	@Test
	void 상세는_같은_기업의_삭제되지_않은_문서만_보여준다() throws Exception {
		UUID document = insertDocument(memberId, "인증서.png", null, "CERTIFICATE", "PNG", 0);
		mockMvc.perform(get(PATH + "/{documentId}", companyId, document)
				.header(DevAuthenticationFilter.HEADER, adminId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.documentId").value(document.toString()))
			.andExpect(jsonPath("$.data.uploadedBy.name").value("회원"))
			.andExpect(jsonPath("$.data.canManage").value(true))
			.andExpect(jsonPath("$.data.view.status").value("ORIGINAL"));

		// 다른 기업 문서는 있다는 사실도 드러내지 않는다
		UUID otherCompany = createCompany();
		UUID otherAdmin = createUser("다른 기업");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(otherAdmin, otherCompany, Instant.now()));
		mockMvc.perform(get(PATH + "/{documentId}", otherCompany, document)
				.header(DevAuthenticationFilter.HEADER, otherAdmin.toString()))
			.andExpect(status().isNotFound());

		jdbc.update("UPDATE company_documents SET document_status = 'DELETED', deleted_at = now(), "
			+ "deletion_reason = 'TEST' WHERE id = ?", document);
		mockMvc.perform(get(PATH + "/{documentId}", companyId, document)
				.header(DevAuthenticationFilter.HEADER, adminId.toString()))
			.andExpect(status().isNotFound());
	}

	@Test
	void PDF는_화면_표시용으로_내려보내고_캐시하지_않는다() throws Exception {
		byte[] pdf = "%PDF-1.7\n본문".getBytes(StandardCharsets.UTF_8);
		UUID document = insertStoredDocument(pdf, "실적 증명서.pdf", "PDF", "pdf");

		mockMvc.perform(get(PATH + "/{documentId}/content", companyId, document)
				.header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(status().isOk())
			.andExpect(content().bytes(pdf))
			.andExpect(header().string(HttpHeaders.CONTENT_TYPE, "application/pdf"))
			// 저장용 첨부(attachment)가 아니라 화면 표시(inline), 한글 이름은 UTF-8
			.andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, startsWith("inline;")))
			.andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION, containsString("filename*=UTF-8''")))
			.andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
			.andExpect(header().string("X-Content-Type-Options", "nosniff"));
	}

	@Test
	void 변환본이_없는_형식은_409와_보기_상태를_준다() throws Exception {
		// PDF 변환기가 꺼진 서버의 HWPX, AI 연결이 없는 서버의 HWP
		for (String[] file : new String[][] {{"소개서.hwpx", "HWPX"}, {"소개서.hwp", "HWP"}}) {
			UUID document = insertDocument(adminId, file[0], null, "PORTFOLIO", file[1], 0);

			mockMvc.perform(get(PATH + "/{documentId}/content", companyId, document)
					.header(DevAuthenticationFilter.HEADER, adminId.toString()))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("DOCUMENT_VIEW_NOT_AVAILABLE"))
				.andExpect(jsonPath("$.error.details.viewStatus").value("NOT_SUPPORTED"));
		}
	}

	@Test
	void 저장소에_파일이_없거나_저장이_끝나지_않았으면_404다() throws Exception {
		// DB에는 저장 완료지만 저장소에 파일이 없다
		UUID missing = insertDocument(adminId, "없는 파일.pdf", null, "OTHER", "PDF", 0);
		mockMvc.perform(get(PATH + "/{documentId}/content", companyId, missing)
				.header(DevAuthenticationFilter.HEADER, adminId.toString()))
			.andExpect(status().isNotFound());

		UUID deleting = insertStoredDocument("%PDF-1.4".getBytes(StandardCharsets.UTF_8), "삭제 중.pdf", "PDF", "pdf");
		jdbc.update("""
			UPDATE company_file_objects SET storage_status = 'DELETE_PENDING'
			WHERE id = (SELECT company_file_object_id FROM company_documents WHERE id = ?)
			""", deleting);
		mockMvc.perform(get(PATH + "/{documentId}/content", companyId, deleting)
				.header(DevAuthenticationFilter.HEADER, adminId.toString()))
			.andExpect(status().isNotFound());
	}

	@Test
	void 관리자_후보는_볼_수_없다() throws Exception {
		UUID otherCompany = createCompany();
		UUID candidate = createUser("후보");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, otherCompany));

		mockMvc.perform(get(PATH, otherCompany).header(DevAuthenticationFilter.HEADER, candidate.toString()))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_REQUIRED"));
	}

	@Test
	void 처리_상태와_사유와_다음_행동을_값으로_준다() throws Exception {
		UUID waiting = insertDocument(memberId, "대기.pdf", null, "PROJECT_EVIDENCE", "PDF", 0);
		UUID ready = insertDocument(memberId, "후보.pdf", null, "PROJECT_EVIDENCE", "PDF", 1);
		UUID readyRun = insertRun(ready, 1, "SUCCEEDED", null, 3, "PENDING");
		UUID empty = insertDocument(memberId, "없음.pdf", null, "CERTIFICATE", "PDF", 2);
		insertRun(empty, 1, "SUCCEEDED", null, 0, "PENDING");
		UUID unsupported = insertDocument(memberId, "재무.pdf", null, "FINANCIAL", "PDF", 3);
		insertRun(unsupported, 1, "FAILED", "DOCUMENT_TYPE_UNSUPPORTED", null, "PENDING");
		UUID failed = insertDocument(memberId, "실패.pdf", null, "PROJECT_EVIDENCE", "PDF", 4);
		insertRun(failed, 1, "FAILED", "AI_SERVICE_UNAVAILABLE", null, "PENDING");
		insertRun(failed, 2, "FAILED", "EXTRACTION_FAILED", null, "PENDING");

		detail(waiting).andExpect(jsonPath("$.data.processing.processingJobId").value(nullValue()))
			.andExpect(jsonPath("$.data.processing.status").value("PROCESSING"))
			.andExpect(jsonPath("$.data.processing.nextAction").value("NONE"))
			.andExpect(jsonPath("$.data.processing.supportTableVersion").value("company-document-support-v1"));
		detail(ready).andExpect(jsonPath("$.data.processing.processingJobId").value(readyRun.toString()))
			.andExpect(jsonPath("$.data.processing.status").value("CANDIDATES_READY"))
			.andExpect(jsonPath("$.data.processing.nextAction").value("CONFIRM_VALUES"))
			.andExpect(jsonPath("$.data.processing.candidateCount").value(3))
			.andExpect(jsonPath("$.data.confirmationStatus").value("PENDING"));
		detail(empty).andExpect(jsonPath("$.data.processing.status").value("NO_CANDIDATES"))
			.andExpect(jsonPath("$.data.processing.nextAction").value("DIRECT_INPUT"))
			.andExpect(jsonPath("$.data.processing.directInputSection").value("PROCUREMENT"));
		detail(unsupported).andExpect(jsonPath("$.data.processing.status").value("UNSUPPORTED"))
			.andExpect(jsonPath("$.data.processing.reason").value("DOCUMENT_TYPE_UNSUPPORTED"))
			.andExpect(jsonPath("$.data.processing.nextAction").value("DIRECT_INPUT"))
			.andExpect(jsonPath("$.data.processing.directInputSection").value("FINANCE"));
		// 최신 시도로 판단한다
		detail(failed).andExpect(jsonPath("$.data.processing.status").value("FAILED"))
			.andExpect(jsonPath("$.data.processing.reason").value("EXTRACTION_FAILED"))
			.andExpect(jsonPath("$.data.processing.nextAction").value("REPROCESS"))
			.andExpect(jsonPath("$.data.processing.directInputSection").value(nullValue()));
	}

	@Test
	void 상세는_성공한_시도의_값_후보를_AI_후보_단위로_묶어_준다() throws Exception {
		UUID document = insertDocument(memberId, "실적.pdf", null, "PROJECT_EVIDENCE", "PDF", 0);
		UUID run = insertRun(document, 1, "SUCCEEDED", null, 2, "PENDING");
		insertValue(run, "PROJECT.projectName", 0, "cand-1", "PROPOSED", """
			{"value":"스마트시티 구축","fieldStatus":"EXTRACTED","reviewReasons":[],"rejectedReason":null,
			 "candidateId":"cand-1","candidateStatus":"AI_DRAFT"}
			""", "사업명: 스마트시티 구축", "{\"spanKey\":\"b-1\"}");
		insertValue(run, "PROJECT.totalAmount", 0, "cand-1", "PROPOSED", """
			{"value":null,"fieldStatus":"UNRESOLVED","reviewReasons":["AMOUNT_UNIT_SCALE_IN_CONTEXT"],
			 "rejectedReason":null,"candidateId":"cand-1","candidateStatus":"AI_DRAFT"}
			""", null, "{}");
		insertValue(run, "CERTIFICATION.certificationName", 1, "cand-2", "INVALID", """
			{"value":"ISO 9001","fieldStatus":"REJECTED","reviewReasons":[],"rejectedReason":"HOLDER_MISMATCH",
			 "candidateId":"cand-2","candidateStatus":"REJECTED"}
			""", null, "{}");
		UUID failed = insertDocument(memberId, "실패.pdf", null, "PROJECT_EVIDENCE", "PDF", 1);
		insertRun(failed, 1, "FAILED", "EXTRACTION_FAILED", null, "PENDING");

		detail(document).andExpect(jsonPath("$.data.extraction.extractionId").value(run.toString()))
			.andExpect(jsonPath("$.data.extraction.confirmationStatus").value("PENDING"))
			.andExpect(jsonPath("$.data.extraction.candidates", hasSize(2)))
			.andExpect(jsonPath("$.data.extraction.candidates[0].candidateId").value("cand-1"))
			.andExpect(jsonPath("$.data.extraction.candidates[0].type").value("PROJECT"))
			.andExpect(jsonPath("$.data.extraction.candidates[0].aiStatus").value("AI_DRAFT"))
			.andExpect(jsonPath("$.data.extraction.candidates[0].decidable").value(true))
			.andExpect(jsonPath("$.data.extraction.candidates[0].decision").value(nullValue()))
			.andExpect(jsonPath("$.data.extraction.candidates[0].fields.projectName.value").value("스마트시티 구축"))
			.andExpect(jsonPath("$.data.extraction.candidates[0].fields.projectName.sourceText")
				.value("사업명: 스마트시티 구축"))
			.andExpect(jsonPath("$.data.extraction.candidates[0].fields.projectName.evidence.spanKey").value("b-1"))
			.andExpect(jsonPath("$.data.extraction.candidates[0].fields.totalAmount.value").value(nullValue()))
			.andExpect(jsonPath("$.data.extraction.candidates[0].fields.totalAmount.fieldStatus").value("UNRESOLVED"))
			.andExpect(jsonPath("$.data.extraction.candidates[0].fields.totalAmount.evidence").value(nullValue()))
			.andExpect(jsonPath("$.data.extraction.candidates[0].fields.totalAmount.reviewReasons[0]")
				.value("AMOUNT_UNIT_SCALE_IN_CONTEXT"))
			.andExpect(jsonPath("$.data.extraction.candidates[1].type").value("CERTIFICATION"))
			.andExpect(jsonPath("$.data.extraction.candidates[1].decidable").value(false))
			.andExpect(jsonPath("$.data.extraction.candidates[1].fields.certificationName.rejectedReason")
				.value("HOLDER_MISMATCH"));
		// 처리 실패 문서와 목록에는 후보가 없다
		detail(failed).andExpect(jsonPath("$.data.extraction").value(nullValue()));
		list(memberId).andExpect(jsonPath("$.data.items[0].extraction").doesNotExist());
	}

	@Test
	void 다시_처리는_최신_시도가_실패한_문서를_기업_연결_회원_누구나_할_수_있다() throws Exception {
		UUID document = insertDocument(memberId, "실패.pdf", null, "PROJECT_EVIDENCE", "PDF", 0);
		insertRun(document, 1, "FAILED", "EXTRACTION_FAILED", null, "PENDING");
		jdbc.update("UPDATE company_documents SET document_status = 'PROCESSING_FAILED' WHERE id = ?", document);
		// 올린 회원이 아닌 다른 회원도 다시 처리할 수 있다
		UUID other = connectMember(companyId, "다른 회원");

		reprocess(other, document).andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.documentStatus").value("PROCESSING"))
			.andExpect(jsonPath("$.data.processing.status").value("PROCESSING"));
		assertThat(jdbc.queryForObject("""
			SELECT attempt_no || ':' || run_status FROM company_document_extraction_runs
			WHERE company_document_id = ? ORDER BY attempt_no DESC LIMIT 1
			""", String.class, document)).isEqualTo("2:QUEUED");
		// 처리 중이면 다시 처리할 수 없다
		reprocess(adminId, document).andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));
		reprocess(adminId, UUID.randomUUID()).andExpect(status().isNotFound());
	}

	@Test
	void 다시_처리는_PDF_변환만_실패한_문서면_변환만_다시_대기에_넣는다() throws Exception {
		UUID document = insertDocument(memberId, "제안서.hwpx", null, "OTHER", "HWPX", 0);
		insertRun(document, 1, "SUCCEEDED", null, 0, "CONFIRMED");
		jdbc.update("""
			INSERT INTO company_document_previews (company_document_id, preview_status, attempt_count, last_error_code)
			VALUES (?, 'FAILED', 3, 'CONVERSION_RETRYABLE')
			""", document);

		reprocess(memberId, document).andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.processing.status").value("CONFIRMED"));
		assertThat(jdbc.queryForMap("""
			SELECT preview_status, attempt_count, last_error_code FROM company_document_previews
			WHERE company_document_id = ?
			""", document)).containsEntry("preview_status", "PENDING").containsEntry("attempt_count", 0)
			.containsEntry("last_error_code", null);
		// AI 처리는 성공 그대로라 새 시도를 만들지 않는다
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_document_extraction_runs WHERE company_document_id = ?",
			Long.class, document)).isEqualTo(1L);
		// 둘 다 실패가 아니면 다시 처리할 수 없다
		reprocess(memberId, document).andExpect(status().isConflict());
	}

	private ResultActions detail(UUID documentId) throws Exception {
		return mockMvc.perform(get(PATH + "/{documentId}", companyId, documentId)
			.header(DevAuthenticationFilter.HEADER, memberId.toString()));
	}

	private ResultActions reprocess(UUID userId, UUID documentId) throws Exception {
		return mockMvc.perform(post(PATH + "/{documentId}/reprocess", companyId, documentId)
			.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private UUID insertRun(UUID documentId, int attemptNo, String runStatus, String errorCode, Integer itemCount,
		String confirmationStatus) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no,
			    content_version, file_hash, extraction_version, error_code, item_count, confirmation_status)
			VALUES (?, ?, ?, ?, 1, 'hash', ?, ?, ?, ?)
			""", id, documentId, runStatus, attemptNo, attemptNo, errorCode, itemCount, confirmationStatus);
		return id;
	}

	private void insertValue(UUID run, String fieldCode, int itemOrder, String candidateId, String proposalStatus,
		String proposedJson, String rawText, String locationJson) {
		jdbc.update("""
			INSERT INTO company_document_extracted_values (id, company_document_extraction_run_id, field_code, item_order,
			    proposed_value_json, raw_text, location_json, proposal_status, candidate_id)
			VALUES (?, ?, ?, ?, ?::jsonb, ?, ?::jsonb, ?, ?)
			""", IdGenerator.newId(), run, fieldCode, itemOrder, proposedJson, rawText, locationJson, proposalStatus,
			candidateId + "." + fieldCode.substring(fieldCode.indexOf('.') + 1));
	}

	// params는 이름·값 쌍
	private ResultActions list(UUID userId, String... params) throws Exception {
		MockHttpServletRequestBuilder request = get(PATH, companyId)
			.header(DevAuthenticationFilter.HEADER, userId.toString());
		for (int i = 0; i < params.length; i += 2) {
			request.param(params[i], params[i + 1]);
		}
		return mockMvc.perform(request);
	}

	private JsonNode read(ResultActions result) throws Exception {
		return jsonMapper.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
	}

	// 업로드 API가 남기는 것과 같은 모양의 파일(076 STORED)·문서(075 UPLOADED). order가 클수록 나중에 올린 문서
	private UUID insertDocument(UUID uploader, String originalName, String displayName, String type, String format,
		int order) {
		UUID fileId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_file_objects (id, storage_uri, content_hash, hash_algorithm, byte_size, storage_status,
			    retention_policy_version, file_format)
			VALUES (?, ?, 'hash', 'SHA-256', 1024, 'STORED', 'v1', ?)
			""", fileId, "company-documents/2026/11/" + fileId + ".bin", format);
		UUID documentId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
			    original_name, display_name, uploaded_at, document_status)
			VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'UPLOADED')
			""", documentId, companyId, uploader, fileId, type, originalName, displayName,
			Timestamp.from(BASE.plusSeconds(order)));
		return documentId;
	}

	// 저장소에 실제 파일을 두고 문서 행을 만든다(원본 보기용)
	private UUID insertStoredDocument(byte[] content, String originalName, String format, String extension) {
		String key = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, extension);
		fileStorage.store(StorageArea.COMPANY_DOCUMENTS, key, new ByteArrayInputStream(content), "application/pdf");
		UUID documentId = insertDocument(adminId, originalName, null, "OTHER", format, 0);
		jdbc.update("""
			UPDATE company_file_objects SET storage_uri = ?
			WHERE id = (SELECT company_file_object_id FROM company_documents WHERE id = ?)
			""", StorageArea.COMPANY_DOCUMENTS.prefix() + "/" + key, documentId);
		return documentId;
	}

	private UUID connectMember(UUID company, String name) {
		UUID userId = createUser(name);
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now())
			""", IdGenerator.newId(), userId, company);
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
