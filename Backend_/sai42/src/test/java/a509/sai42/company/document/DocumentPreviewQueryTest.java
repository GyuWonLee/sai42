package a509.sai42.company.document;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.integration.preview.PdfPreviewConverter;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * HWPX·DOCX 원본 보기(6.12A)는 저장해 둔 변환본 PDF(157)를 보여준다. 변환기가 켜진 서버(가짜 부품 빈)를 가정한다.
 * 변환기가 꺼진 서버의 NOT_SUPPORTED는 {@code DocumentQueryApiTest}가 본다.
 */
@IntegrationTest
@AutoConfigureMockMvc
class DocumentPreviewQueryTest {

	private static final String PATH = DocumentController.PATH;
	private static final String PDF = "%PDF-1.7 converted";

	@MockitoBean
	PdfPreviewConverter converter;

	@Autowired
	MockMvc mockMvc;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	FileStorage fileStorage;

	@Autowired
	UserRepository users;

	@Autowired
	CompanyRepository companies;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;
	private UUID adminId;
	private UUID documentId;

	@BeforeEach
	void setUp() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
		adminId = users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", "관리자", "{bcrypt}not-used",
			Instant.now())).getId();
		transactionTemplate.executeWithoutResult(status ->
			membershipCommands.confirmFirstAdmin(adminId, companyId, Instant.now()));
		documentId = insertHwpxDocument();
	}

	@Test
	void 변환_상태가_보기_상태로_보인다() throws Exception {
		detail().andExpect(jsonPath("$.data.view.status").value("CONVERSION_PENDING"));

		setPreview("PROCESSING", null);
		detail().andExpect(jsonPath("$.data.view.status").value("CONVERSION_PROCESSING"));

		setPreview("FAILED", null);
		detail().andExpect(jsonPath("$.data.view.status").value("CONVERSION_FAILED"));

		setPreview("READY", storePdf(true));
		detail().andExpect(jsonPath("$.data.view.status").value("CONVERSION_READY"));
		list().andExpect(jsonPath("$.data.items[0].view.status").value("CONVERSION_READY"));
	}

	@Test
	void 변환이_끝나면_원본_보기는_저장해_둔_PDF를_inline으로_준다() throws Exception {
		setPreview("READY", storePdf(true));

		openContent().andExpect(status().isOk())
			.andExpect(header().string("Content-Type", "application/pdf"))
			.andExpect(header().string("X-Document-Preview", "converted"))
			.andExpect(header().string("Cache-Control", "no-store"))
			.andExpect(header().string("X-Content-Type-Options", "nosniff"))
			.andExpect(header().string("Content-Disposition", Matchers.allOf(Matchers.startsWith("inline"),
				Matchers.containsString(".pdf"))))
			.andExpect(content().string(PDF));
		// 보기는 변환을 부르지 않는다(업로드 때 대기에 넣고 작업이 바꾼다)
		verifyNoInteractions(converter);
	}

	@Test
	void 변환이_끝나지_않았으면_409이고_상태를_알려_준다() throws Exception {
		openContent().andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("DOCUMENT_VIEW_NOT_AVAILABLE"))
			.andExpect(jsonPath("$.error.details.viewStatus").value("CONVERSION_PENDING"));

		setPreview("FAILED", null);
		openContent().andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.details.viewStatus").value("CONVERSION_FAILED"));
		verifyNoInteractions(converter);
	}

	@Test
	void 변환본_파일이_저장소에_없으면_404다() throws Exception {
		setPreview("READY", storePdf(false));

		openContent().andExpect(status().isNotFound());
	}

	private ResultActions detail() throws Exception {
		return mockMvc.perform(get(PATH + "/{documentId}", companyId, documentId)
			.header(DevAuthenticationFilter.HEADER, adminId.toString())).andExpect(status().isOk());
	}

	private ResultActions list() throws Exception {
		return mockMvc.perform(get(PATH, companyId).header(DevAuthenticationFilter.HEADER, adminId.toString()))
			.andExpect(status().isOk());
	}

	private ResultActions openContent() throws Exception {
		return mockMvc.perform(get(PATH + "/{documentId}/content", companyId, documentId)
			.header(DevAuthenticationFilter.HEADER, adminId.toString()));
	}

	private void setPreview(String status, UUID fileId) {
		jdbc.update("""
			UPDATE company_document_previews SET preview_status = ?, company_file_object_id = ?
			WHERE company_document_id = ?
			""", status, fileId, documentId);
	}

	// 변환본 PDF 076 행. uploaded가 false면 저장소에는 올리지 않는다(정합성 깨짐)
	private UUID storePdf(boolean uploaded) {
		String key = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, "pdf");
		if (uploaded) {
			fileStorage.store(StorageArea.COMPANY_DOCUMENTS, key,
				new ByteArrayInputStream(PDF.getBytes(StandardCharsets.UTF_8)), "application/pdf");
		}
		UUID file = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_file_objects (id, storage_uri, content_hash, hash_algorithm, byte_size, storage_status,
			                                  retention_policy_version, file_format)
			VALUES (?, ?, 'hash', 'SHA-256', 18, 'STORED', ?, 'PDF')
			""", file, StorageArea.COMPANY_DOCUMENTS.prefix() + "/" + key, DocumentPreviewRepository.RETENTION_POLICY);
		return file;
	}

	private UUID insertHwpxDocument() {
		String key = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, "hwpx");
		fileStorage.store(StorageArea.COMPANY_DOCUMENTS, key,
			new ByteArrayInputStream("hwpx".getBytes(StandardCharsets.UTF_8)), "application/hwp+zip");
		UUID file = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_file_objects (id, storage_uri, content_hash, hash_algorithm, byte_size, storage_status,
			                                  retention_policy_version, file_format)
			VALUES (?, ?, 'hash', 'SHA-256', 4, 'STORED', 'v1', 'HWPX')
			""", file, StorageArea.COMPANY_DOCUMENTS.prefix() + "/" + key);
		UUID document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
			                               original_name, uploaded_at, document_status)
			VALUES (?, ?, ?, ?, 'OTHER', '제안서.hwpx', now(), 'PROCESSED')
			""", document, companyId, adminId, file);
		jdbc.update("INSERT INTO company_document_previews (company_document_id, preview_status) VALUES (?, 'PENDING')",
			document);
		return document;
	}
}
