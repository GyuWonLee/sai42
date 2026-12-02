package a509.sai42.company.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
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
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidation.Target;
import a509.sai42.common.analysis.AnalysisInvalidationGateway;
import a509.sai42.common.analysis.InvalidationResult;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;
import a509.sai42.integration.storage.StoredObjectNotFoundException;
import a509.sai42.notice.retention.ChecklistDocumentLinkReleaser;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 기업 문서 삭제(API 6.12B)와 삭제 영향 조회.
 */
@IntegrationTest
@AutoConfigureMockMvc
class DocumentDeletionApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/documents/{documentId}";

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

	// 분석 무효화 연결부(운영 구현은 `analysis` 모듈). 호출 인자·실패 롤백을 본다
	@MockitoBean
	AnalysisInvalidationGateway gateway;

	@MockitoSpyBean
	FileStorage fileStorage;

	@MockitoSpyBean
	ChecklistDocumentLinkReleaser checklistLinks;

	private UUID companyId;
	private UUID adminId;
	private UUID memberId;
	private UUID documentId;
	private UUID runId;
	private String storageKey;

	@BeforeEach
	void setUp() throws Exception {
		when(gateway.invalidate(any())).thenAnswer(invocation ->
			new InvalidationResult(invocation.<AnalysisInvalidation>getArgument(0).invalidationId(), 2));
		companyId = createCompany();
		adminId = createUser("관리자");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		memberId = connectMember("회원");
		documentId = insertDocument(memberId, "PROCESSED");
		storageKey = attachStoredFile(documentId);
		runId = insertRun(documentId);
		insertValue(runId, "cand-1", "PROJECT", Map.of("projectName", "\"스마트시티 구축\""));
		insertValue(runId, "cand-2", "CERTIFICATION", Map.of("certificationName", "\"ISO 9001\""));
		insertValue(runId, "cand-3", "PROJECT", Map.of("projectName", "\"고친 사업\""));
		// 회원이 후보를 모두 맞다고 확인해 프로필 항목 3개가 생긴다
		mockMvc.perform(put(PATH + "/extractions/{extractionId}/confirmation", companyId, documentId, runId)
				.header(DevAuthenticationFilter.HEADER, memberId.toString()).header("Idempotency-Key", "key-setup-" + runId)
				.contentType(MediaType.APPLICATION_JSON).content("""
					{"confirmationMode":"FINAL","decisions":[
					  {"candidateId":"cand-1","decision":"ACCEPT"},
					  {"candidateId":"cand-2","decision":"ACCEPT","certType":"ISO_9001"},
					  {"candidateId":"cand-3","decision":"ACCEPT"}]}
					"""))
			.andExpect(status().isOk());
	}

	@Test
	void 자료함_목록과_상세는_삭제_영향과_같은_기준으로_반영된_항목과_고친_항목_수를_보여_준다() throws Exception {
		UUID unconfirmed = insertDocument(memberId, "UPLOADED");
		markEdited(itemId("고친 사업"));

		String list = mockMvc.perform(get("/api/v1/companies/{companyId}/documents", companyId)
				.param("size", "100").header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		String confirmed = "$.data.items[?(@.documentId == '" + documentId + "')]";
		assertThat(JsonPath.<List<String>>read(list, confirmed + ".appliedItems[*].label"))
			.containsExactlyInAnyOrder("스마트시티 구축", "ISO 9001");
		assertThat(JsonPath.<List<Integer>>read(list, confirmed + ".editedItemCount")).containsExactly(1);
		String other = "$.data.items[?(@.documentId == '" + unconfirmed + "')]";
		assertThat(JsonPath.<List<Object>>read(list, other + ".appliedItems[*]")).isEmpty();
		assertThat(JsonPath.<List<Integer>>read(list, other + ".editedItemCount")).containsExactly(0);

		mockMvc.perform(get(PATH, companyId, documentId).header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.appliedItems", hasSize(2)))
			.andExpect(jsonPath("$.data.appliedItems[*].field").value(containsInAnyOrder("project",
				"certifications")))
			.andExpect(jsonPath("$.data.appliedItems[*].itemId").isNotEmpty())
			.andExpect(jsonPath("$.data.editedItemCount").value(1));
		impact(memberId, documentId).andExpect(jsonPath("$.data.removedProfileItems", hasSize(2)))
			.andExpect(jsonPath("$.data.keptEditedItemCount").value(1));
	}

	@Test
	void 삭제_영향은_함께_빠질_항목과_고쳐서_남는_항목_수를_알려_주고_아무것도_바꾸지_않는다() throws Exception {
		UUID edited = itemId("고친 사업");
		// 확인 뒤 회원이 6.11로 고친 항목(최신이 직접 입력)은 문서를 지워도 남는다
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, supersedes_ref, item_id, item_version, item_status)
			SELECT ?, company_id, author_user_id, field_code, '{"title":"고친 사업(수정)"}'::jsonb, scope_json,
			       'DIRECT_INPUT', 'UNVERIFIED', now(), id, item_id, 2, 'ACTIVE'
			FROM user_supplements WHERE item_id = ?
			""", IdGenerator.newId(), edited);
		long before = supplementCount();

		String body = impact(memberId, documentId).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.documentId").value(documentId.toString()))
			.andExpect(jsonPath("$.data.removedProfileItems", hasSize(2)))
			.andExpect(jsonPath("$.data.removedProfileItems[*].label").value(containsInAnyOrder("스마트시티 구축",
				"ISO 9001")))
			.andExpect(jsonPath("$.data.removedProfileItems[*].field").value(containsInAnyOrder("project",
				"certifications")))
			.andExpect(jsonPath("$.data.keptEditedItemCount").value(1))
			.andExpect(jsonPath("$.data.processingCancelled").value(false))
			.andReturn().getResponse().getContentAsString();
		List<String> removedIds = JsonPath.read(body, "$.data.removedProfileItems[*].itemId");
		assertThat(removedIds).doesNotContain(edited.toString());
		assertThat(supplementCount()).isEqualTo(before);

		// 관리자도 볼 수 있다. AI 처리 중인 문서는 처리가 취소된다고 알려 준다
		UUID processing = insertDocument(memberId, "UPLOADED");
		impact(adminId, processing).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.removedProfileItems", hasSize(0)))
			.andExpect(jsonPath("$.data.processingCancelled").value(true));
	}

	@Test
	void 삭제_영향은_기업_연결_회원_누구나_보고_없는_문서는_404다() throws Exception {
		UUID other = connectMember("다른 회원");
		impact(other, documentId).andExpect(status().isOk());
		impact(memberId, UUID.randomUUID()).andExpect(status().isNotFound());
		jdbc.update("""
			UPDATE company_documents SET document_status = 'DELETED', deleted_at = now(), deletion_reason = 'TEST'
			WHERE id = ?
			""", documentId);
		impact(memberId, documentId).andExpect(status().isNotFound());
	}

	@Test
	void 문서를_지우면_무효화_뒤_문서_내용_파기_항목_제외_재분석_파일_삭제까지_한다() throws Exception {
		UUID edited = itemId("고친 사업");
		markEdited(edited);
		UUID kept = itemId("스마트시티 구축");
		// 처리 결과 원문과 다시 처리 중인 시도, 등록된 색인이 있는 문서
		jdbc.update("""
			UPDATE company_document_extraction_runs
			SET parse_result_id = 'prs-1', parse_result_sha256 = 'sha', parse_result_json = '{"parsedDocument":{}}'::jsonb,
			    model_response_json = '{"id":"resp-1"}'::jsonb
			WHERE id = ?
			""", runId);
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no,
			    content_version, file_hash, extraction_version)
			VALUES (?, ?, 'QUEUED', 2, 1, 'hash', 2)
			""", IdGenerator.newId(), documentId);
		jdbc.update("UPDATE company_documents SET index_status = 'READY', index_version = 'idx-1' WHERE id = ?",
			documentId);
		long values = valueRowCount();

		String body = delete(memberId, documentId).andExpect(status().isOk())
			.andExpect(jsonPath("$.data.deleted").value(true))
			.andExpect(jsonPath("$.data.invalidatedAnalysisCount").value(2))
			.andExpect(jsonPath("$.data.removedProfileItemIds", hasSize(2)))
			.andExpect(jsonPath("$.warnings[0].code").value("REANALYSIS_PENDING"))
			.andReturn().getResponse().getContentAsString();

		ArgumentCaptor<AnalysisInvalidation> invalidation = ArgumentCaptor.forClass(AnalysisInvalidation.class);
		verify(gateway).invalidate(invalidation.capture());
		assertThat(invalidation.getValue().reason()).isEqualTo("COMPANY_EVIDENCE_DELETED");
		assertThat(invalidation.getValue().target()).isEqualTo(new Target("COMPANY_DOCUMENT", documentId.toString()));
		assertThat(jdbc.queryForMap("""
			SELECT document_status, deletion_reason, deleted_by_user_id, index_status FROM company_documents WHERE id = ?
			""", documentId)).containsEntry("document_status", "DELETED").containsEntry("deletion_reason", "USER_DELETED")
			.containsEntry("deleted_by_user_id", memberId).containsEntry("index_status", "DELETE_PENDING");
		assertThat(jdbc.queryForList("""
			SELECT attempt_no || ':' || run_status || ':' || (parse_result_json IS NULL) || ':' || (model_response_json IS NULL)
			FROM company_document_extraction_runs WHERE company_document_id = ? ORDER BY attempt_no
			""", String.class, documentId)).containsExactly("1:SUCCEEDED:true:true", "2:CANCELLED:true:true");
		// 후보·확인 기록은 남긴다
		assertThat(valueRowCount()).isEqualTo(values);
		assertThat(latestStatus(kept)).isEqualTo("DELETED");
		assertThat(latestStatus(edited)).isEqualTo("ACTIVE");
		String dispatch = JsonPath.read(body, "$.data.dispatchRequestId");
		assertThat(jdbc.queryForObject("SELECT trigger_type FROM company_outbox_events WHERE id = ?::uuid",
			String.class, dispatch)).isEqualTo("COMPANY_EVIDENCE_DELETED");
		// 커밋 뒤 저장 파일을 바로 지운다
		assertThat(jdbc.queryForObject("""
			SELECT f.storage_status || ':' || f.deletion_reason FROM company_file_objects f
			JOIN company_documents d ON d.company_file_object_id = f.id WHERE d.id = ?
			""", String.class, documentId)).isEqualTo("DELETED:DOCUMENT_DELETED");
		assertThatThrownBy(() -> fileStorage.open(StorageArea.COMPANY_DOCUMENTS, storageKey))
			.isInstanceOf(StoredObjectNotFoundException.class);
		// 지운 문서는 상세·후보 확인·다시 삭제 모두 404
		mockMvc.perform(get(PATH, companyId, documentId).header(DevAuthenticationFilter.HEADER, memberId.toString()))
			.andExpect(status().isNotFound());
		mockMvc.perform(put(PATH + "/extractions/{extractionId}/confirmation", companyId, documentId, runId)
				.header(DevAuthenticationFilter.HEADER, memberId.toString()).header("Idempotency-Key", "key-after-delete")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"confirmationMode\":\"PARTIAL\",\"decisions\":[{\"candidateId\":\"cand-1\",\"decision\":\"REJECT\"}]}"))
			.andExpect(status().isNotFound());
		delete(memberId, documentId).andExpect(status().isNotFound());
		// 준비 항목에 연결된 이 문서는 같은 트랜잭션에서 연결을 푼다
		verify(checklistLinks).releaseByCompanyDocument(eq(documentId), any());
	}

	@Test
	void 올린_회원이_아니어도_연결_회원이면_지울_수_있고_지운_회원을_남긴다() throws Exception {
		UUID other = connectMember("다른 회원");
		delete(other, documentId).andExpect(status().isOk());
		// 등록된 색인이 없으면 색인도 바로 삭제됨이다
		assertThat(jdbc.queryForMap("""
			SELECT index_status, deleted_by_user_id FROM company_documents WHERE id = ?
			""", documentId)).containsEntry("index_status", "DELETED").containsEntry("deleted_by_user_id", other);
	}

	@Test
	void 색인_전용_재파싱_중인_문서도_지울_수_있고_재파싱은_버린다() throws Exception {
		jdbc.update("""
			UPDATE company_documents SET index_status = 'REFRESHING', index_version = 'idx-1',
			    index_refresh_service_job_id = ?, index_refresh_attempt_no = 2, index_refresh_ai_job_id = 'apj-refresh',
			    index_refresh_started_at = now(), index_next_retry_at = now()
			WHERE id = ?
			""", UUID.randomUUID(), documentId);

		delete(memberId, documentId).andExpect(status().isOk());

		assertThat(jdbc.queryForMap("""
			SELECT index_status, index_refresh_service_job_id, index_refresh_ai_job_id FROM company_documents WHERE id = ?
			""", documentId)).containsEntry("index_status", "DELETE_PENDING")
			.containsEntry("index_refresh_service_job_id", null).containsEntry("index_refresh_ai_job_id", null);
	}

	@Test
	void 분석_무효화가_실패하면_아무것도_지우지_않고_503이다() throws Exception {
		doThrow(new IllegalStateException("분석 무효화 장애")).when(gateway).invalidate(any());
		long supplements = supplementCount();

		delete(memberId, documentId).andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.error.code").value("ANALYSIS_INVALIDATION_FAILED"));

		assertThat(jdbc.queryForObject("SELECT document_status FROM company_documents WHERE id = ?", String.class,
			documentId)).isEqualTo("PROCESSED");
		assertThat(supplementCount()).isEqualTo(supplements);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_outbox_events WHERE company_id = ? AND trigger_type = 'COMPANY_EVIDENCE_DELETED'
			""", Long.class, companyId)).isZero();
		verify(fileStorage, never()).delete(eq(StorageArea.COMPANY_DOCUMENTS), anyString());
	}

	@Test
	void 저장소에서_바로_지우지_못해도_삭제는_끝나고_파일은_정리_작업이_다시_한다() throws Exception {
		doThrow(new StorageException("저장소 장애")).when(fileStorage).delete(StorageArea.COMPANY_DOCUMENTS, storageKey);

		delete(memberId, documentId).andExpect(status().isOk());

		assertThat(jdbc.queryForObject("""
			SELECT f.storage_status FROM company_file_objects f
			JOIN company_documents d ON d.company_file_object_id = f.id WHERE d.id = ?
			""", String.class, documentId)).isEqualTo("DELETE_FAILED");
	}

	@Test
	void 문서를_지우면_변환본_PDF도_저장소에서_지우고_변환_행을_없앤다() throws Exception {
		String previewKey = attachStoredFile(IdGenerator.newId());
		UUID previewFile = jdbc.queryForObject("SELECT id FROM company_file_objects WHERE storage_uri = ?", UUID.class,
			StorageArea.COMPANY_DOCUMENTS.prefix() + "/" + previewKey);
		jdbc.update("""
			INSERT INTO company_document_previews (company_document_id, preview_status, company_file_object_id)
			VALUES (?, 'READY', ?)
			""", documentId, previewFile);

		delete(memberId, documentId).andExpect(status().isOk());

		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_document_previews WHERE company_document_id = ?",
			Long.class, documentId)).isZero();
		assertThat(jdbc.queryForObject("SELECT storage_status FROM company_file_objects WHERE id = ?", String.class,
			previewFile)).isEqualTo("DELETED");
		assertThat(fileStorage.exists(StorageArea.COMPANY_DOCUMENTS, previewKey)).isFalse();
		assertThat(fileStorage.exists(StorageArea.COMPANY_DOCUMENTS, storageKey)).isFalse();
	}

	private ResultActions delete(UUID userId, UUID document) throws Exception {
		return mockMvc.perform(MockMvcRequestBuilders.delete(PATH, companyId, document)
			.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	// 확인 뒤 회원이 6.11로 고친 항목(최신이 직접 입력)
	private void markEdited(UUID itemId) {
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, supersedes_ref, item_id, item_version, item_status)
			SELECT ?, company_id, author_user_id, field_code, '{"title":"고친 사업(수정)"}'::jsonb, scope_json,
			       'DIRECT_INPUT', 'UNVERIFIED', now(), id, item_id, 2, 'ACTIVE'
			FROM user_supplements WHERE item_id = ?
			""", IdGenerator.newId(), itemId);
	}

	private String latestStatus(UUID itemId) {
		return jdbc.queryForObject("""
			SELECT item_status FROM user_supplements WHERE item_id = ? ORDER BY item_version DESC LIMIT 1
			""", String.class, itemId);
	}

	private long valueRowCount() {
		return jdbc.queryForObject("""
			SELECT (SELECT count(*) FROM company_document_extracted_values WHERE company_document_extraction_run_id = ?)
			     + (SELECT count(*) FROM company_document_value_reviews r
			        JOIN company_document_extracted_values v ON v.id = r.company_document_extracted_value_id
			        WHERE v.company_document_extraction_run_id = ?)
			""", Long.class, runId, runId);
	}

	// 실제 저장소에 파일을 두고 문서에 연결한다
	private String attachStoredFile(UUID document) {
		String key = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, "pdf");
		fileStorage.store(StorageArea.COMPANY_DOCUMENTS, key,
			new ByteArrayInputStream("%PDF-1.4 delete".getBytes(StandardCharsets.UTF_8)), "application/pdf");
		UUID file = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_file_objects (id, storage_uri, content_hash, hash_algorithm, byte_size, storage_status,
			    retention_policy_version, file_format)
			VALUES (?, ?, 'hash', 'SHA-256', 15, 'STORED', 'v1', 'PDF')
			""", file, StorageArea.COMPANY_DOCUMENTS.prefix() + "/" + key);
		jdbc.update("UPDATE company_documents SET company_file_object_id = ? WHERE id = ?", file, document);
		return key;
	}

	private ResultActions impact(UUID userId, UUID document) throws Exception {
		return mockMvc.perform(get(PATH + "/deletion-impact", companyId, document)
			.header(DevAuthenticationFilter.HEADER, userId.toString()));
	}

	private UUID itemId(String title) {
		return jdbc.queryForObject("""
			SELECT item_id FROM user_supplements WHERE company_id = ? AND value_json->>'title' = ? LIMIT 1
			""", UUID.class, companyId, title);
	}

	private long supplementCount() {
		return jdbc.queryForObject("SELECT count(*) FROM user_supplements WHERE company_id = ?", Long.class, companyId);
	}

	// 078 필드 행. values는 AI 필드 이름 → JSON 값 글자
	private void insertValue(UUID run, String candidateId, String type, Map<String, String> values) {
		values.forEach((field, json) -> jdbc.update("""
			INSERT INTO company_document_extracted_values (id, company_document_extraction_run_id, field_code, item_order,
			    proposed_value_json, location_json, proposal_status, candidate_id)
			VALUES (?, ?, ?, ?, jsonb_build_object('value', ?::jsonb, 'candidateId', ?, 'candidateStatus', 'AI_DRAFT'),
			        '{}'::jsonb, 'PROPOSED', ?)
			""", IdGenerator.newId(), run, type + "." + field, Integer.parseInt(candidateId.substring(5)), json,
			candidateId, candidateId + "." + field));
	}

	private UUID insertRun(UUID document) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no,
			    content_version, file_hash, extraction_version, item_count)
			VALUES (?, ?, 'SUCCEEDED', 1, 1, 'hash', 1, 3)
			""", id, document);
		return id;
	}

	private UUID insertDocument(UUID uploader, String documentStatus) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name,
			    uploaded_at, document_status)
			VALUES (?, ?, ?, 'PROJECT_EVIDENCE', '실적.pdf', now(), ?)
			""", id, companyId, uploader, documentStatus);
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
