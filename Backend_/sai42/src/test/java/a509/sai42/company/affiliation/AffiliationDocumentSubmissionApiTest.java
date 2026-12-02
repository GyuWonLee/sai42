package a509.sai42.company.affiliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.RequestHasher;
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
 * 소속 확인 서류 제출(API 명세 6.6). 저장소는 테스트용 로컬 저장소이고, 실패·경합은 저장소 스파이로 만든다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class AffiliationDocumentSubmissionApiTest {

	private static final String PATH = AffiliationVerificationController.PATH + "/documents";
	private static final StorageArea AREA = StorageArea.AFFILIATION_DOCUMENTS;
	private static final byte[] PDF = "%PDF-1.7\n사업자등록증".getBytes(StandardCharsets.UTF_8);
	private static final byte[] PNG = {(byte)0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 1, 2, 3};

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
	void 두_서류를_내면_검토_대기가_되고_제한_영역에_저장된다() throws Exception {
		byte[] license = pdf("license");
		byte[] evidence = png("evidence");

		submit(candidateId, newKey(), license, evidence)
			.andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.status").value("OPERATOR_REVIEW_PENDING"))
			.andExpect(jsonPath("$.data.method").value("MANUAL"))
			.andExpect(jsonPath("$.data.submittedAt").isString())
			.andExpect(jsonPath("$.data.documents.length()").value(2))
			.andExpect(jsonPath("$.data.documents[0].documentType").value("BUSINESS_LICENSE"))
			.andExpect(jsonPath("$.data.documents[0].submissionNo").value(1))
			.andExpect(jsonPath("$.data.documents[1].documentType").value("EMPLOYMENT_EVIDENCE"))
			.andExpect(jsonPath("$.data.documents[1].submissionNo").value(1));

		assertThat(connectionStatus(candidateId)).isEqualTo("AFFILIATION_IN_PROGRESS");
		List<Map<String, Object>> items = jdbc.queryForList("""
			SELECT item ->> 'document_type' AS document_type, item ->> 'storage_ref' AS storage_ref,
			       item ->> 'sha256' AS sha256, item ->> 'format' AS format, item ->> 'disposal_status' AS disposal
			FROM company_affiliation_requests r, jsonb_array_elements(r.submitted_documents_json) item
			WHERE r.id = ?
			""", verificationId);
		assertThat(items).hasSize(2);
		assertThat(items.get(0)).containsEntry("document_type", "BUSINESS_LICENSE")
			.containsEntry("sha256", RequestHasher.sha256(license)).containsEntry("format", "PDF")
			.containsEntry("disposal", "NOT_REQUIRED");
		assertThat(items.get(1)).containsEntry("format", "PNG");
		for (Map<String, Object> item : items) {
			Map<String, Object> file = jdbc.queryForMap("""
				SELECT storage_status, storage_uri, retention_policy_version FROM company_file_objects WHERE id = ?
				""", UUID.fromString((String)item.get("storage_ref")));
			assertThat(file).containsEntry("storage_status", "STORED")
				.containsEntry("retention_policy_version", "affiliation-document-v1");
			String uri = (String)file.get("storage_uri");
			// 원본 파일 이름은 저장 키에 넣지 않는다
			assertThat(uri).startsWith(AREA.prefix() + "/").doesNotContain("license");
			assertThat(fileStorage.exists(AREA, key(uri))).isTrue();
		}
	}

	@Test
	void 같은_키로_다시_보내면_같은_결과를_주고_파일은_한_벌만_남는다() throws Exception {
		String key = newKey();
		byte[] license = pdf("license");
		byte[] evidence = png("evidence");
		submit(candidateId, key, license, evidence).andExpect(status().isAccepted());

		submit(candidateId, key, license, evidence)
			.andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.status").value("OPERATOR_REVIEW_PENDING"))
			.andExpect(jsonPath("$.data.documents.length()").value(2));

		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_file_objects WHERE content_hash = ?",
			Integer.class, RequestHasher.sha256(license))).isEqualTo(1);
	}

	@Test
	void 재제출하면_회차가_늘고_처음_제출_시각은_그대로다() throws Exception {
		submit(candidateId, newKey(), pdf("first"), png("first")).andExpect(status().isAccepted());
		Timestamp firstSubmittedAt = jdbc.queryForObject(
			"SELECT submitted_at FROM company_affiliation_requests WHERE id = ?", Timestamp.class, verificationId);
		// 운영자가 재제출을 요청했다
		jdbc.update("""
			UPDATE company_affiliation_requests SET status = 'RESUBMISSION_REQUIRED', reviewed_at = now()
			WHERE id = ?
			""", verificationId);

		submit(candidateId, newKey(), pdf("second"), png("second"))
			.andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.status").value("OPERATOR_REVIEW_PENDING"))
			.andExpect(jsonPath("$.data.documents.length()").value(4))
			.andExpect(jsonPath("$.data.documents[2].submissionNo").value(2))
			.andExpect(jsonPath("$.data.documents[3].submissionNo").value(2));

		assertThat(jdbc.queryForObject("SELECT submitted_at FROM company_affiliation_requests WHERE id = ?",
			Timestamp.class, verificationId)).isEqualTo(firstSubmittedAt);
	}

	@Test
	void PDF_PNG_JPG가_아니면_415이고_아무것도_남기지_않는다() throws Exception {
		byte[] license = pdf("license");
		byte[] hwpx = zip("mimetype", "application/hwp+zip", "Contents/section0.xml", "<hs/>");
		byte[] docx = zip("[Content_Types].xml", "<Types/>", "word/document.xml", "<w:document/>");
		byte[] hwp = {(byte)0xD0, (byte)0xCF, 0x11, (byte)0xE0, (byte)0xA1, (byte)0xB1, 0x1A, (byte)0xE1};

		for (byte[] content : List.of(hwpx, docx, hwp)) {
			submit(candidateId, newKey(), license, content)
				.andExpect(status().isUnsupportedMediaType())
				.andExpect(jsonPath("$.error.code").value("FILE_TYPE_NOT_SUPPORTED"))
				.andExpect(jsonPath("$.error.message").value("소속 확인 서류는 PDF, PNG, JPG 파일만 제출할 수 있습니다."));
		}
		assertThat(statusOf(verificationId)).isEqualTo("DOCUMENTS_REQUIRED");
		assertThat(affiliationFiles(license)).isEmpty();
	}

	@Test
	void 서류_하나가_빠지거나_비었거나_10MB를_넘으면_거절한다() throws Exception {
		byte[] license = pdf("license");
		byte[] evidence = png("evidence");
		mockMvc.perform(multipart(PATH, verificationId).file(part("businessLicense", license))
				.header(DevAuthenticationFilter.HEADER, candidateId.toString()).header("Idempotency-Key", newKey()))
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));

		submit(candidateId, newKey(), license, new byte[0])
			.andExpect(status().isUnprocessableEntity())
			.andExpect(jsonPath("$.error.code").value("VALIDATION_ERROR"))
			.andExpect(jsonPath("$.error.fieldErrors[0].field").value("employmentEvidence"));

		byte[] large = Arrays.copyOf(PDF, (int)AffiliationDocumentUpload.MAX_FILE_BYTES + 1);
		submit(candidateId, newKey(), large, evidence)
			.andExpect(status().isContentTooLarge())
			.andExpect(jsonPath("$.error.code").value("FILE_SIZE_EXCEEDED"));

		submit(candidateId, null, license, evidence)
			.andExpect(status().isBadRequest())
			.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
		assertThat(statusOf(verificationId)).isEqualTo("DOCUMENTS_REQUIRED");
		assertThat(affiliationFiles(license, evidence)).isEmpty();
	}

	@Test
	void 남의_요청_종료된_요청_검토_대기_요청에는_낼_수_없다() throws Exception {
		submit(createUser("other"), newKey(), pdf("a"), png("a"))
			.andExpect(status().isNotFound());

		submit(candidateId, newKey(), pdf("b"), png("b")).andExpect(status().isAccepted());
		submit(candidateId, newKey(), pdf("c"), png("c"))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("STATE_CONFLICT"));

		mockMvc.perform(delete(AffiliationVerificationController.PATH, verificationId)
			.header(DevAuthenticationFilter.HEADER, candidateId.toString())).andExpect(status().isOk());
		submit(candidateId, newKey(), pdf("d"), png("d"))
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_CLOSED"));
	}

	@Test
	void 올리는_사이_요청이_닫히면_올린_서류를_바로_지운다() throws Exception {
		// 두 번째 서류를 올린 직후 다른 사용자가 최초 관리자로 확정된다
		UUID admin = createUser("admin");
		doAnswer(invocation -> {
			Object stored = invocation.callRealMethod();
			if (((String)invocation.getArgument(1)).endsWith(".png")) {
				transactionTemplate.executeWithoutResult(status ->
					membershipCommands.confirmFirstAdmin(admin, companyId, Instant.now()));
			}
			return stored;
		}).when(fileStorage).store(eq(AREA), anyString(), any(), anyString());

		byte[] license = pdf("license");
		byte[] evidence = png("evidence");
		submit(candidateId, newKey(), license, evidence)
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_CLOSED"));

		assertThat(statusOf(verificationId)).isEqualTo("SUPERSEDED");
		List<Map<String, Object>> files = affiliationFiles(license, evidence);
		assertThat(files).hasSize(2);
		for (Map<String, Object> file : files) {
			// 076 예약은 정리 작업이 닫는다
			assertThat(file).containsEntry("storage_status", "UPLOAD_PENDING");
			assertThat(fileStorage.exists(AREA, key((String)file.get("storage_uri")))).isFalse();
		}
	}

	@Test
	void 저장소에_올리지_못하면_503이고_먼저_올린_서류도_지운다() throws Exception {
		doThrow(new StorageException("저장소 오류")).when(fileStorage)
			.store(eq(AREA), anyString(), any(), eq("image/png"));

		byte[] license = pdf("license");
		byte[] evidence = png("evidence");
		submit(candidateId, newKey(), license, evidence)
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.error.code").value("TEMPORARILY_UNAVAILABLE"));

		assertThat(statusOf(verificationId)).isEqualTo("DOCUMENTS_REQUIRED");
		assertThat(connectionStatus(candidateId)).isEqualTo("AFFILIATION_REQUIRED");
		for (Map<String, Object> file : affiliationFiles(license, evidence)) {
			assertThat(file).containsEntry("storage_status", "UPLOAD_PENDING");
			assertThat(fileStorage.exists(AREA, key((String)file.get("storage_uri")))).isFalse();
		}
	}

	private ResultActions submit(UUID userId, String key, byte[] license, byte[] evidence) throws Exception {
		var request = multipart(PATH, verificationId).file(part("businessLicense", license))
			.file(part("employmentEvidence", evidence)).header(DevAuthenticationFilter.HEADER, userId.toString());
		if (key != null) {
			request.header("Idempotency-Key", key);
		}
		return mockMvc.perform(request);
	}

	private static MockMultipartFile part(String name, byte[] content) {
		return new MockMultipartFile(name, name + "-원본.bin", "application/octet-stream", content);
	}

	// 테스트마다 내용이 달라 해시로 파일 행을 구분할 수 있다
	private static byte[] pdf(String text) {
		return ("%PDF-1.7\n" + text + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
	}

	private static byte[] png(String text) {
		byte[] suffix = (text + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
		byte[] content = Arrays.copyOf(PNG, PNG.length + suffix.length);
		System.arraycopy(suffix, 0, content, PNG.length, suffix.length);
		return content;
	}

	private static byte[] zip(String... entries) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			for (int i = 0; i < entries.length; i += 2) {
				zip.putNextEntry(new ZipEntry(entries[i]));
				zip.write(entries[i + 1].getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
		}
		return out.toByteArray();
	}

	private static String newKey() {
		return "key-" + UUID.randomUUID();
	}

	private static String key(String storageUri) {
		return storageUri.substring(AREA.prefix().length() + 1);
	}

	// 이 테스트가 만든 소속 확인 서류 예약(같은 시각 다른 테스트 행과 섞이지 않게 이번 테스트 시작 뒤의 것만)
	private List<Map<String, Object>> affiliationFiles(byte[]... contents) {
		return jdbc.queryForList("""
			SELECT storage_status, storage_uri FROM company_file_objects
			WHERE retention_policy_version = 'affiliation-document-v1' AND content_hash = ANY (?)
			""", (Object)java.util.Arrays.stream(contents).map(RequestHasher::sha256).toArray(String[]::new));
	}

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
