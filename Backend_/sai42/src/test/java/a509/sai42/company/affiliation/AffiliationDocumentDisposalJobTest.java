package a509.sai42.company.affiliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 종료된 소속 확인 요청의 제출 서류 파기. 서류는 실제 제출 API로 올리고, 저장소 실패는 스파이로 만든다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class AffiliationDocumentDisposalJobTest {

	private static final StorageArea AREA = StorageArea.AFFILIATION_DOCUMENTS;
	private static final String OPERATOR_PATH = "/api/v1/operator/affiliation-verifications";

	@Autowired
	AffiliationDocumentDisposalJob job;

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

	@MockitoSpyBean
	FileStorage fileStorage;

	private UUID companyId;
	private UUID candidateId;
	private UUID verificationId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		candidateId = createUser("candidate");
		verificationId = registerCandidate(candidateId, companyId);
	}

	@AfterEach
	void tearDown() {
		reset(fileStorage);
	}

	@Test
	void 철회하면_바로_서류를_지우고_종류와_해시만_남긴다() throws Exception {
		submitDocuments();
		List<String> keys = storedKeys();
		assertThat(keys).hasSize(2).allMatch(key -> fileStorage.exists(AREA, key));

		withdraw();

		assertThat(disposal()).containsEntry("disposal_status", "SUCCEEDED");
		assertThat(keys).noneMatch(key -> fileStorage.exists(AREA, key));
		List<Map<String, Object>> items = items();
		assertThat(items).hasSize(2).allSatisfy(item -> {
			assertThat(item.get("storage_ref")).isNull();
			assertThat(item.get("disposal_status")).isEqualTo("SUCCEEDED");
			assertThat(item.get("disposed_at")).isNotNull();
			assertThat(item.get("sha256")).isNotNull();
			assertThat(item.get("document_type")).isNotNull();
		});
		assertThat(fileRows()).hasSize(2).allSatisfy(file -> assertThat(file)
			.containsEntry("storage_status", "DELETED")
			.containsEntry("deletion_reason", AffiliationDocumentDisposalJob.DELETION_REASON));
	}

	@Test
	void 다른_사용자가_관리자가_돼_대체된_요청의_서류는_작업이_지운다() throws Exception {
		submitDocuments();
		List<String> keys = storedKeys();
		UUID admin = createUser("admin");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(admin, companyId, Instant.now()));
		assertThat(disposal()).containsEntry("disposal_status", "PENDING");

		runUntilDone();

		assertThat(disposal()).containsEntry("disposal_status", "SUCCEEDED");
		assertThat(keys).noneMatch(key -> fileStorage.exists(AREA, key));
	}

	@Test
	void 요청자가_탈퇴해_닫힌_요청의_서류도_작업이_지운다() throws Exception {
		submitDocuments();
		List<String> keys = storedKeys();
		transactionTemplate.executeWithoutResult(status -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			membershipCommands.leaveForWithdrawal(candidateId, companyId, Instant.now());
		});
		assertThat(disposal()).containsEntry("disposal_status", "PENDING");

		runUntilDone();

		assertThat(disposal()).containsEntry("disposal_status", "SUCCEEDED");
		assertThat(keys).noneMatch(key -> fileStorage.exists(AREA, key));
	}

	@Test
	void 저장소에서_지우지_못하면_실패로_두고_다음_시각에_다시_지운다() throws Exception {
		submitDocuments();
		List<String> keys = storedKeys();
		doThrow(new StorageException("저장소 오류")).when(fileStorage).delete(eq(AREA), anyString());

		withdraw();

		Map<String, Object> failed = disposal();
		assertThat(failed).containsEntry("disposal_status", "FAILED").containsEntry("disposal_attempt_count", 1);
		assertThat(failed.get("disposal_next_retry_at")).isNotNull();
		assertThat(failed.get("disposal_lease_token")).isNull();
		assertThat(items()).allSatisfy(item -> {
			assertThat(item.get("storage_ref")).isNotNull();
			assertThat(item.get("disposal_error")).isEqualTo(AffiliationDisposal.STORAGE_DELETE_FAILED);
			assertThat(item.get("disposal_failed_at")).isNotNull();
		});
		assertThat(job.state(verificationId).orElseThrow().disposal())
			.returns(AffiliationEnums.DisposalStatus.FAILED, AffiliationDisposal::status)
			.returns(1, AffiliationDisposal::attemptCount)
			.returns(AffiliationDisposal.STORAGE_DELETE_FAILED, AffiliationDisposal::lastError)
			.satisfies(state -> assertThat(state.lastFailedAt()).isNotNull());

		// 다음 시각 전에는 다시 잡지 않는다
		reset(fileStorage);
		job.disposeNow(verificationId);
		assertThat(disposal()).containsEntry("disposal_status", "FAILED");

		jdbc.update("UPDATE company_affiliation_requests SET disposal_next_retry_at = now() - interval '1 minute' "
			+ "WHERE id = ?", verificationId);
		runUntilDone();

		assertThat(disposal()).containsEntry("disposal_status", "SUCCEEDED");
		assertThat(keys).noneMatch(key -> fileStorage.exists(AREA, key));
		// 다 지우면 실패 기록도 지운다
		assertThat(items()).allSatisfy(item -> {
			assertThat(item.get("disposal_error")).isNull();
			assertThat(item.get("disposal_failed_at")).isNull();
		});
	}

	@Test
	void 운영자는_파기_실패를_상세와_목록에서_보고_바로_다시_시도한다() throws Exception {
		UUID operatorId = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operatorId);
		// 진행 중 요청은 다시 시도할 수 없다
		mockMvc.perform(post(OPERATOR_PATH + "/{id}/disposal-retries", verificationId)
				.header(DevAuthenticationFilter.HEADER, operatorId.toString()))
			.andExpect(status().isConflict());
		submitDocuments();
		doThrow(new StorageException("저장소 오류")).when(fileStorage).delete(eq(AREA), anyString());
		withdraw();
		reset(fileStorage);

		mockMvc.perform(get(OPERATOR_PATH + "/{id}", verificationId)
				.header(DevAuthenticationFilter.HEADER, operatorId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.disposal.status").value("FAILED"))
			.andExpect(jsonPath("$.data.disposal.attemptCount").value(1))
			.andExpect(jsonPath("$.data.disposal.lastError").value(AffiliationDisposal.STORAGE_DELETE_FAILED))
			.andExpect(jsonPath("$.data.disposal.lastFailedAt").isNotEmpty());
		mockMvc.perform(get(OPERATOR_PATH).param("disposalStatus", "FAILED").param("size", "100")
				.header(DevAuthenticationFilter.HEADER, operatorId.toString()))
			.andExpect(jsonPath("$.data.items[?(@.verificationId == '" + verificationId + "')].disposalStatus")
				.value("FAILED"));
		// 운영자가 아니면 403
		mockMvc.perform(post(OPERATOR_PATH + "/{id}/disposal-retries", verificationId)
				.header(DevAuthenticationFilter.HEADER, candidateId.toString()))
			.andExpect(status().isForbidden());

		// 저장소를 부를 때는 이미 "재시도 시작" 감사가 커밋돼 있다(지운 뒤 멈춰도 누가 시작했는지 남는다)
		List<Long> startedAtDelete = new ArrayList<>();
		doAnswer(call -> {
			startedAtDelete.add(jdbc.queryForObject("""
				SELECT count(*) FROM operator_audit_logs
				WHERE target_id = ? AND action_type = 'AFFILIATION_DOCUMENT_DISPOSAL_RETRY_STARTED'
				""", Long.class, verificationId));
			return call.callRealMethod();
		}).when(fileStorage).delete(eq(AREA), anyString());

		mockMvc.perform(post(OPERATOR_PATH + "/{id}/disposal-retries", verificationId)
				.header(DevAuthenticationFilter.HEADER, operatorId.toString()))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
			.andExpect(jsonPath("$.data.lastError").doesNotExist());
		assertThat(startedAtDelete).isNotEmpty().containsOnly(1L);
		assertThat(disposal()).containsEntry("disposal_status", "SUCCEEDED");
		Map<String, Object> started = jdbc.queryForMap("""
			SELECT before_state_json ->> 'status' AS before, before_state_json ->> 'lastError' AS before_error,
			       after_state_json ->> 'attemptId' AS attempt
			FROM operator_audit_logs WHERE target_id = ? AND action_type = 'AFFILIATION_DOCUMENT_DISPOSAL_RETRY_STARTED'
			""", verificationId);
		assertThat(started).containsEntry("before", "FAILED")
			.containsEntry("before_error", AffiliationDisposal.STORAGE_DELETE_FAILED);
		Map<String, Object> result = jdbc.queryForMap("""
			SELECT after_state_json ->> 'status' AS after, after_state_json ->> 'attemptId' AS attempt,
			       after_state_json::text AS after_json
			FROM operator_audit_logs WHERE target_id = ? AND action_type = 'AFFILIATION_DOCUMENT_DISPOSAL_RETRIED'
			""", verificationId);
		// 결과는 시작과 같은 시도 ID로 잇는다
		assertThat(result).containsEntry("after", "SUCCEEDED").containsEntry("attempt", started.get("attempt"));
		assertThat((String)result.get("after_json")).doesNotContain("storage", AREA.prefix());
		// 이미 다 지웠으면 다시 시도할 것이 없다
		mockMvc.perform(post(OPERATOR_PATH + "/{id}/disposal-retries", verificationId)
				.header(DevAuthenticationFilter.HEADER, operatorId.toString()))
			.andExpect(status().isConflict());
		mockMvc.perform(post(OPERATOR_PATH + "/{id}/disposal-retries", UUID.randomUUID())
				.header(DevAuthenticationFilter.HEADER, operatorId.toString()))
			.andExpect(status().isNotFound());
	}

	@Test
	void 지우는_사이_잠금을_잃으면_다른_실행의_상태를_이_시도의_결과로_남기지_않는다() throws Exception {
		UUID operatorId = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operatorId);
		submitDocuments();
		doThrow(new StorageException("저장소 오류")).when(fileStorage).delete(eq(AREA), anyString());
		withdraw();
		reset(fileStorage);
		// 지우는 동안 잠금이 끝나 다른 실행이 이어받았다(그 실행은 아직 파기 중)
		UUID otherRun = UUID.randomUUID();
		doAnswer(call -> {
			jdbc.update("""
				UPDATE company_affiliation_requests
				SET disposal_lease_token = ?, disposal_lease_expires_at = now() + interval '5 minutes' WHERE id = ?
				""", otherRun, verificationId);
			return call.callRealMethod();
		}).when(fileStorage).delete(eq(AREA), anyString());

		mockMvc.perform(post(OPERATOR_PATH + "/{id}/disposal-retries", verificationId)
				.header(DevAuthenticationFilter.HEADER, operatorId.toString()))
			.andExpect(status().isConflict());

		// 이 시도는 결과를 기록하지 못했고, 다른 실행의 PROCESSING을 이 시도의 결과로 남기지 않는다
		assertThat(disposal()).containsEntry("disposal_status", "PROCESSING")
			.containsEntry("disposal_lease_token", otherRun);
		Map<String, Object> result = jdbc.queryForMap("""
			SELECT after_state_json ->> 'leaseLost' AS lease_lost, after_state_json ->> 'status' AS status
			FROM operator_audit_logs WHERE target_id = ? AND action_type = 'AFFILIATION_DOCUMENT_DISPOSAL_RETRIED'
			""", verificationId);
		assertThat(result).containsEntry("lease_lost", "true").containsEntry("status", null);
	}

	@Test
	void 자동_작업이_먼저_잡은_요청은_수동_재시도가_409이고_감사를_남기지_않는다() throws Exception {
		UUID operatorId = createUser("operator");
		jdbc.update("UPDATE users SET service_role = 'OPERATOR' WHERE id = ?", operatorId);
		submitDocuments();
		doThrow(new StorageException("저장소 오류")).when(fileStorage).delete(eq(AREA), anyString());
		withdraw();
		reset(fileStorage);
		List<String> keys = storedKeys();
		// 상태를 읽은 뒤 선점하기 전에 자동 작업이 잡은 것과 같다(잠금 유효)
		jdbc.update("""
			UPDATE company_affiliation_requests
			SET disposal_status = 'PROCESSING', disposal_lease_token = ?, disposal_lease_expires_at = now() + interval '5 minutes'
			WHERE id = ?
			""", UUID.randomUUID(), verificationId);

		mockMvc.perform(post(OPERATOR_PATH + "/{id}/disposal-retries", verificationId)
				.header(DevAuthenticationFilter.HEADER, operatorId.toString()))
			.andExpect(status().isConflict());

		assertThat(disposal()).containsEntry("disposal_status", "PROCESSING");
		assertThat(keys).allMatch(key -> fileStorage.exists(AREA, key));
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM operator_audit_logs
			WHERE target_id = ? AND action_type IN ('AFFILIATION_DOCUMENT_DISPOSAL_RETRY_STARTED',
			                                        'AFFILIATION_DOCUMENT_DISPOSAL_RETRIED')
			""", Long.class, verificationId)).isZero();
	}

	@Test
	void 다른_실행이_잡고_있는_요청은_잠금이_만료될_때까지_건드리지_않는다() throws Exception {
		submitDocuments();
		List<String> keys = storedKeys();
		UUID otherRun = UUID.randomUUID();
		transactionTemplate.executeWithoutResult(status -> {
			membershipCommands.confirmFirstAdmin(createUser("admin"), companyId, Instant.now());
		});
		jdbc.update("""
			UPDATE company_affiliation_requests
			SET disposal_status = 'PROCESSING', disposal_lease_token = ?,
			    disposal_lease_expires_at = now() + interval '5 minutes'
			WHERE id = ?
			""", otherRun, verificationId);

		job.disposeNow(verificationId);
		assertThat(disposal()).containsEntry("disposal_status", "PROCESSING");
		assertThat(keys).allMatch(key -> fileStorage.exists(AREA, key));

		// 그 실행이 멈춰 잠금이 만료됐다
		jdbc.update("UPDATE company_affiliation_requests SET disposal_lease_expires_at = now() - interval '1 minute' "
			+ "WHERE id = ?", verificationId);
		job.disposeNow(verificationId);

		assertThat(disposal()).containsEntry("disposal_status", "SUCCEEDED");
		assertThat(keys).noneMatch(key -> fileStorage.exists(AREA, key));
	}

	@Test
	void 서류를_내지_않고_닫힌_요청은_파기_대상이_아니다() throws Exception {
		withdraw();

		job.disposeNow(verificationId);

		assertThat(disposal()).containsEntry("disposal_status", "NOT_REQUIRED");
	}

	// 다른 테스트가 남긴 파기 대기 행이 먼저 잡힐 수 있어 이 요청이 끝날 때까지 돌린다
	private void runUntilDone() {
		for (int i = 0; i < 10 && !"SUCCEEDED".equals(disposal().get("disposal_status")); i++) {
			job.disposeDue();
		}
	}

	private void submitDocuments() throws Exception {
		mockMvc.perform(multipart(AffiliationVerificationController.PATH + "/documents", verificationId)
				.file(new MockMultipartFile("businessLicense", "a.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.file(new MockMultipartFile("employmentEvidence", "b.pdf", "application/pdf",
					("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8)))
				.header(DevAuthenticationFilter.HEADER, candidateId.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID()))
			.andExpect(status().isAccepted());
	}

	private void withdraw() throws Exception {
		mockMvc.perform(delete(AffiliationVerificationController.PATH, verificationId)
			.header(DevAuthenticationFilter.HEADER, candidateId.toString())).andExpect(status().isOk());
	}

	private Map<String, Object> disposal() {
		return jdbc.queryForMap("""
			SELECT disposal_status, disposal_attempt_count, disposal_next_retry_at, disposal_lease_token
			FROM company_affiliation_requests WHERE id = ?
			""", verificationId);
	}

	private List<Map<String, Object>> items() {
		return jdbc.queryForList("""
			SELECT item ->> 'storage_ref' AS storage_ref, item ->> 'disposal_status' AS disposal_status,
			       item ->> 'disposed_at' AS disposed_at, item ->> 'sha256' AS sha256,
			       item ->> 'document_type' AS document_type, item ->> 'disposal_error' AS disposal_error,
			       item ->> 'disposal_failed_at' AS disposal_failed_at
			FROM company_affiliation_requests r, jsonb_array_elements(r.submitted_documents_json) item
			WHERE r.id = ?
			""", verificationId);
	}

	// 제출 때 남긴 076 행(해시로 찾는다: 파기 뒤 storage_ref가 지워져도 남는다)
	private List<Map<String, Object>> fileRows() {
		return jdbc.queryForList("""
			SELECT f.storage_status, f.deletion_reason, f.storage_uri
			FROM company_file_objects f
			WHERE f.retention_policy_version = 'affiliation-document-v1' AND f.content_hash IN (
			    SELECT item ->> 'sha256'
			    FROM company_affiliation_requests r, jsonb_array_elements(r.submitted_documents_json) item
			    WHERE r.id = ?)
			""", verificationId);
	}

	private List<String> storedKeys() {
		return fileRows().stream()
			.map(file -> ((String)file.get("storage_uri")).substring(AREA.prefix().length() + 1)).toList();
	}

	private UUID registerCandidate(UUID userId, UUID company) {
		return transactionTemplate.execute(status -> {
			membershipCommands.registerAdminCandidate(userId, company);
			return affiliationRequests.save(CompanyAffiliationRequest.documentsRequired(company, userId,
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
