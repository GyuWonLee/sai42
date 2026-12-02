package a509.sai42.company.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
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

import com.jayway.jsonpath.JsonPath;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.integration.storage.StorageException;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 기업 문서 업로드(6.12). 저장소는 테스트용 로컬 저장소이고, 실패·정리 선점은 저장소 스파이로 만든다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class DocumentUploadApiTest {

	private static final String PATH = "/api/v1/companies/{companyId}/documents";
	private static final byte[] PDF = "%PDF-1.7\n실적 증명".getBytes(StandardCharsets.UTF_8);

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

	@MockitoSpyBean
	FileStorage fileStorage;

	private UUID companyId;
	private UUID adminId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		adminId = createUser("관리자");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
	}

	@AfterEach
	void tearDown() {
		reset(fileStorage);
	}

	@Test
	void 올리면_파일을_저장하고_문서를_만들어_목록과_보기에서_바로_보인다() throws Exception {
		String response = upload(adminId, "key-" + UUID.randomUUID(), file("실적증명서.pdf", PDF), "PROJECT_EVIDENCE",
			"2025 실적")
			.andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.displayName").value("2025 실적"))
			.andExpect(jsonPath("$.data.originalName").value("실적증명서.pdf"))
			.andExpect(jsonPath("$.data.fileFormat").value("PDF"))
			.andExpect(jsonPath("$.data.byteSize").value(PDF.length))
			.andExpect(jsonPath("$.data.documentStatus").value("UPLOADED"))
			.andExpect(jsonPath("$.data.uploadedBy.name").value("관리자"))
			.andExpect(jsonPath("$.data.view.status").value("ORIGINAL"))
			.andExpect(jsonPath("$.data.processingJobId").doesNotExist())
			.andReturn().getResponse().getContentAsString();
		String documentId = JsonPath.read(response, "$.data.documentId");

		Map<String, Object> file = jdbc.queryForMap("""
			SELECT f.storage_status, f.storage_uri, f.content_hash, f.byte_size, f.file_format
			FROM company_documents d JOIN company_file_objects f ON f.id = d.company_file_object_id
			WHERE d.id = ?
			""", UUID.fromString(documentId));
		assertThat(file).containsEntry("storage_status", "STORED").containsEntry("file_format", "PDF")
			.containsEntry("byte_size", (long)PDF.length);
		// 저장 키에 원본 이름을 넣지 않는다
		assertThat((String)file.get("storage_uri")).startsWith("company-documents/").doesNotContain("실적");
		assertThat(fileStorage.exists(StorageArea.COMPANY_DOCUMENTS, key(file))).isTrue();

		mockMvc.perform(get(PATH + "/{documentId}/content", companyId, documentId)
				.header(DevAuthenticationFilter.HEADER, adminId.toString()))
			.andExpect(status().isOk());
	}

	@Test
	void HWPX_DOCX는_올릴_때_PDF_변환_대기로_넣고_PDF는_넣지_않는다() throws Exception {
		String hwpx = documentId(upload(adminId, "key-" + UUID.randomUUID(), file("제안서.hwpx",
			zip("mimetype", "application/hwp+zip", "Contents/section0.xml", "<hs:sec/>")), "OTHER", null));
		String docx = documentId(upload(adminId, "key-" + UUID.randomUUID(), file("제안서.docx",
			zip("[Content_Types].xml", "<Types/>", "word/document.xml", "<w:document/>")), "OTHER", null));
		String pdf = documentId(upload(adminId, "key-" + UUID.randomUUID(), file("실적.pdf", PDF), "OTHER", null));

		assertThat(jdbc.queryForList("""
				SELECT company_document_id FROM company_document_previews
				WHERE company_document_id IN (?, ?, ?) AND preview_status = 'PENDING' AND attempt_count = 0
				""", UUID.class, UUID.fromString(hwpx), UUID.fromString(docx), UUID.fromString(pdf)))
			.containsExactlyInAnyOrder(UUID.fromString(hwpx), UUID.fromString(docx));
	}

	@Test
	void 같은_멱등_키로_다시_보내면_새로_만들지_않고_다른_파일이면_409다() throws Exception {
		String key = "key-" + UUID.randomUUID();
		String first = JsonPath.read(upload(adminId, key, file("a.pdf", PDF), "OTHER", null)
			.andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString(), "$.data.documentId");

		upload(adminId, key, file("a.pdf", PDF), "OTHER", null)
			.andExpect(status().isAccepted())
			.andExpect(jsonPath("$.data.documentId").value(first));
		assertThat(documentCount()).isEqualTo(1);

		upload(adminId, key, file("b.pdf", "%PDF-1.4 다른 파일".getBytes(StandardCharsets.UTF_8)), "OTHER", null)
			.andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_KEY_REUSED"));
	}

	@Test
	void 형식_크기_멱등_키_권한을_검사한다() throws Exception {
		// 확장자만 PDF인 텍스트
		upload(adminId, "key-" + UUID.randomUUID(), file("위장.pdf", "그냥 글자".getBytes(StandardCharsets.UTF_8)),
			"OTHER", null)
			.andExpect(status().isUnsupportedMediaType())
			.andExpect(jsonPath("$.error.code").value("FILE_TYPE_NOT_SUPPORTED"));
		// 암호 걸린 HWP는 거절하고, 안내 문구에 받는 형식(HWP 포함)을 적는다
		upload(adminId, "key-" + UUID.randomUUID(), file("암호.hwp", HwpFormatDetectorTest.fixture(2, true)), "OTHER",
			null)
			.andExpect(status().isUnsupportedMediaType())
			.andExpect(jsonPath("$.error.message").value("PDF, HWPX, HWP, DOCX, PNG, JPG 파일만 업로드할 수 있습니다."));
		upload(adminId, "key-" + UUID.randomUUID(), file("빈.pdf", new byte[0]), "OTHER", null)
			.andExpect(status().isUnprocessableContent());
		byte[] large = new byte[20 * 1024 * 1024 + 1];
		System.arraycopy(PDF, 0, large, 0, PDF.length);
		upload(adminId, "key-" + UUID.randomUUID(), file("큰.pdf", large), "OTHER", null)
			.andExpect(status().isContentTooLarge())
			.andExpect(jsonPath("$.error.code").value("FILE_SIZE_EXCEEDED"));
		upload(adminId, null, file("a.pdf", PDF), "OTHER", null).andExpect(status().isBadRequest());

		UUID otherCompany = createCompany();
		UUID candidate = createUser("후보");
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.registerAdminCandidate(candidate, otherCompany));
		mockMvc.perform(multipart(PATH, otherCompany).file(file("a.pdf", PDF)).param("documentType", "OTHER")
				.header(DevAuthenticationFilter.HEADER, candidate.toString())
				.header("Idempotency-Key", "key-" + UUID.randomUUID()))
			.andExpect(status().isForbidden())
			.andExpect(jsonPath("$.error.code").value("AFFILIATION_VERIFICATION_REQUIRED"));
		assertThat(documentCount()).isZero();
	}

	@Test
	void 저장소에_올리지_못하면_503이고_문서는_없이_예약만_남는다() throws Exception {
		doThrow(new StorageException("저장소 오류")).when(fileStorage)
			.store(eq(StorageArea.COMPANY_DOCUMENTS), anyString(), any(), anyString());

		upload(adminId, "key-" + UUID.randomUUID(), file("a.pdf", PDF), "OTHER", null)
			.andExpect(status().isServiceUnavailable())
			.andExpect(jsonPath("$.error.retryable").value(true));

		assertThat(documentCount()).isZero();
		assertThat(jdbc.queryForList("""
			SELECT storage_status FROM company_file_objects WHERE content_hash = ?
			""", String.class, RequestHasher.sha256(PDF))).contains("UPLOAD_PENDING");
	}

	@Test
	void 정리_작업이_예약을_먼저_가져가면_올린_파일을_지우고_503이다() throws Exception {
		byte[] content = ("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
		String hash = RequestHasher.sha256(content);
		// 저장소에 올린 직후 정리 작업이 예약을 선점한다
		doAnswer(invocation -> {
			Object stored = invocation.callRealMethod();
			jdbc.update("UPDATE company_file_objects SET storage_status = 'DELETE_PENDING' WHERE content_hash = ?",
				hash);
			return stored;
		}).when(fileStorage).store(eq(StorageArea.COMPANY_DOCUMENTS), anyString(), any(), anyString());

		upload(adminId, "key-" + UUID.randomUUID(), file("a.pdf", content), "OTHER", null)
			.andExpect(status().isServiceUnavailable());

		assertThat(documentCount()).isZero();
		Map<String, Object> file = jdbc.queryForMap(
			"SELECT storage_status, storage_uri FROM company_file_objects WHERE content_hash = ?", hash);
		assertThat(file).containsEntry("storage_status", "DELETE_PENDING");
		assertThat(fileStorage.exists(StorageArea.COMPANY_DOCUMENTS, key(file))).isFalse();
	}

	@Test
	void 정리가_끝난_뒤_늦게_올린_파일의_보상_삭제도_실패하면_다시_정리_대상으로_돌린다() throws Exception {
		byte[] content = ("%PDF-1.7 " + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8);
		String hash = RequestHasher.sha256(content);
		// 올리는 사이 정리 작업이 예약을 지우고 끝냈다(DELETED, 업로드 포기)
		doAnswer(invocation -> {
			Object stored = invocation.callRealMethod();
			jdbc.update("""
				UPDATE company_file_objects SET storage_status = 'DELETED', deleted_at = now(),
				    deletion_reason = 'UPLOAD_ABANDONED'
				WHERE content_hash = ?
				""", hash);
			return stored;
		}).when(fileStorage).store(eq(StorageArea.COMPANY_DOCUMENTS), anyString(), any(), anyString());
		// 업로드 쪽 보상 삭제도 실패한다
		doThrow(new StorageException("저장소 오류")).when(fileStorage)
			.delete(eq(StorageArea.COMPANY_DOCUMENTS), anyString());

		upload(adminId, "key-" + UUID.randomUUID(), file("a.pdf", content), "OTHER", null)
			.andExpect(status().isServiceUnavailable());

		assertThat(documentCount()).isZero();
		// 공통 규칙의 유일한 역방향 예외: 정리 작업이 남은 객체를 다시 지우게 한다
		assertThat(jdbc.queryForObject("SELECT storage_status FROM company_file_objects WHERE content_hash = ?",
			String.class, hash)).isEqualTo("DELETE_FAILED");
	}

	private ResultActions upload(UUID userId, String key, MockMultipartFile file, String type, String displayName)
		throws Exception {
		var request = multipart(PATH, companyId).file(file).param("documentType", type)
			.header(DevAuthenticationFilter.HEADER, userId.toString());
		if (displayName != null) {
			request.param("displayName", displayName);
		}
		if (key != null) {
			request.header("Idempotency-Key", key);
		}
		return mockMvc.perform(request);
	}

	private static String documentId(ResultActions upload) throws Exception {
		return JsonPath.read(upload.andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString(),
			"$.data.documentId");
	}

	// 이름·내용 쌍으로 ZIP을 만든다(HWPX·DOCX 판별용)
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

	private static MockMultipartFile file(String name, byte[] content) {
		return new MockMultipartFile("file", name, "application/octet-stream", content);
	}

	private static String key(Map<String, Object> file) {
		return ((String)file.get("storage_uri")).substring(StorageArea.COMPANY_DOCUMENTS.prefix().length() + 1);
	}

	private long documentCount() {
		return jdbc.queryForObject("SELECT count(*) FROM company_documents WHERE company_id = ?", Long.class,
			companyId);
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
