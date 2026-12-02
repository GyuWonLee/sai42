package a509.sai42.notice.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.integration.preview.PdfPreviewConverter;
import a509.sai42.integration.preview.PreviewResult;
import a509.sai42.integration.preview.PreviewResult.Outcome;
import a509.sai42.integration.preview.PreviewSourceFormat;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 공고 첨부 원본 보기(지연 판별·변환)를 실제 DB(003·006·007)와 테스트 저장소로 확인한다. 변환기는 대역이다(테스트 설정에는 공용
 * 변환 부품 빈이 없다 → 대기 행의 보기 상태는 NOT_SUPPORTED로 보인다).
 */
@IntegrationTest
@AutoConfigureMockMvc
class NoticeAttachmentPreviewApiTest {

	private static final Instant T = Instant.parse("2026-11-06T01:00:00Z");
	private static final String ACCESS = "/api/v1/notices/{noticeId}/original-access";
	private static final String CONTENT = "/api/v1/notices/{noticeId}/attachments/{documentId}/content";
	private static final byte[] PDF = "%PDF-1.4\n공고문".getBytes(StandardCharsets.UTF_8);

	@Autowired
	MockMvc mockMvc;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	FileStorage storage;

	@Autowired
	NoticeDocumentPreviewRepository previews;

	@Autowired
	TransactionTemplate transactions;

	UUID user;

	@BeforeEach
	void setUp() {
		user = users.save(User.signUp("view-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
		// 다른 테스트가 남긴 대기 행을 이 테스트의 작업자가 집지 않게 비운다
		jdbc.update("UPDATE notice_document_preview SET preview_status = 'FAILED' "
			+ "WHERE preview_status IN ('PENDING', 'PROCESSING') AND lease_token IS NULL");
	}

	@Test
	void PDF는_처음_보기에서_판별해_원본을_inline으로_주고_목록에_ORIGINAL로_보인다() throws Exception {
		UUID notice = opportunity();
		UUID version = revision(notice, "NOT_READY");
		UUID pdf = document(version, "ntceSpecDocUrl1", "공고문.pdf", storedObject(PDF, "pdf"));

		// 보기 전에도 확장자로 미리 정한다(FE 11-12): .pdf는 바로 보기
		access(notice).andExpect(jsonPath("$.data.attachments[0].viewStatus").value("ORIGINAL"));
		view(notice, pdf).andExpect(status().isOk())
			.andExpect(header().string("Content-Type", "application/pdf"))
			.andExpect(header().string("X-Document-Preview", "original"))
			.andExpect(header().string("Cache-Control", "no-store"))
			.andExpect(content().bytes(PDF));
		access(notice).andExpect(jsonPath("$.data.attachments[0].viewStatus").value("ORIGINAL"))
			.andExpect(jsonPath("$.data.attachments[0].downloadFormat").value("ORIGINAL"));
	}

	@Test
	void HWPX는_대기로_두고_409를_주며_변환되면_변환본_PDF를_준다() throws Exception {
		UUID notice = opportunity();
		UUID version = revision(notice, "NOT_READY");
		UUID hwpx = document(version, "ntceSpecDocUrl1", "과업지시서.hwpx",
			storedObject(NoticeAttachmentFormatTest.hwpx(), "hwpx"));

		// 테스트 설정에는 변환 부품이 없어 대기 행이 NOT_SUPPORTED로 보인다(기업 문서와 같은 규칙)
		view(notice, hwpx).andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.code").value("DOCUMENT_VIEW_NOT_AVAILABLE"))
			.andExpect(jsonPath("$.error.details.viewStatus").value("NOT_SUPPORTED"));
		assertThat(previewState(hwpx)).isEqualTo("PENDING:HWPX:0");

		FakeConverter converter = new FakeConverter();
		converter.next.add(Outcome.BUSY);
		converter.next.add(Outcome.RETRYABLE);
		converter.next.add(Outcome.OK);
		NoticeAttachmentPreviewWorker worker = worker(converter);

		// BUSY는 횟수를 세지 않고 미룬다, RETRYABLE은 세고 미룬다
		assertThat(worker.runOnce()).isTrue();
		assertThat(previewState(hwpx)).isEqualTo("PENDING:HWPX:0");
		due(hwpx);
		assertThat(worker.runOnce()).isTrue();
		assertThat(previewState(hwpx)).isEqualTo("PENDING:HWPX:1");
		due(hwpx);
		assertThat(worker.runOnce()).isTrue();
		assertThat(previewState(hwpx)).isEqualTo("READY:HWPX:2");
		assertThat(converter.formats).containsOnly(PreviewSourceFormat.HWPX);
		assertThat(jdbc.queryForObject("""
			SELECT p.source_sha256=d.content_hash FROM notice_document_preview p JOIN document d ON d.id=p.document_id WHERE p.document_id=?
			""",Boolean.class,hwpx)).isTrue();

		view(notice, hwpx).andExpect(status().isOk())
			.andExpect(header().string("Content-Type", "application/pdf"))
			.andExpect(header().string("X-Document-Preview", "converted"))
			.andExpect(content().bytes(FakeConverter.OUTPUT));
		access(notice).andExpect(jsonPath("$.data.attachments[0].viewStatus").value("CONVERSION_READY"));
		// 11-16: 변환본이 있으면 내려받기도 PDF(파일 이름 .pdf), 원본은 originalDownloadUrl
		String previewKey = jdbc.queryForObject("""
			SELECT substr(o.storage_uri, length('notice-attachments/') + 1)
			FROM notice_document_preview p JOIN stored_object o ON o.id = p.stored_object_id WHERE p.document_id = ?
			""", String.class, hwpx);
		tools.jackson.databind.JsonNode attachment = tools.jackson.databind.json.JsonMapper.builder().build().readTree(access(notice).andReturn().getResponse().getContentAsString())
			.at("/data/attachments/0");
		assertThat(attachment.at("/downloadFormat").asText()).isEqualTo("PDF");
		assertThat(attachment.at("/downloadUrl").asText()).contains(previewKey).contains(".pdf");
		assertThat(attachment.at("/originalDownloadUrl").asText()).isNotEqualTo(attachment.at("/downloadUrl").asText())
			.doesNotContain(previewKey);
		assertThat(attachment.at("/mimeType").asText()).isNotEqualTo("application/pdf");
		assertThat(jdbc.queryForObject("""
			SELECT o.storage_status || ':' || o.retention_class || ':' || left(o.storage_uri, 19)
			FROM notice_document_preview p JOIN stored_object o ON o.id = p.stored_object_id WHERE p.document_id = ?
			""", String.class, hwpx)).isEqualTo("STORED:notice-attachment-preview-v1:notice-attachments/");
		// 더 할 일이 없다
		assertThat(worker.runOnce()).isFalse();
	}

	@Test
	void 변환기가_쉬는_중이면_선점하지_않고_다시_해도_안_되면_FAILED_HWP는_NOT_SUPPORTED() throws Exception {
		UUID notice = opportunity();
		UUID version = revision(notice, "NOT_READY");
		UUID docx = document(version, "ntceSpecDocUrl1", "제안요청서.docx", storedObject(docx(), "docx"));
		UUID hwp = document(version, "ntceSpecDocUrl2", "과업지시서.hwp",
			storedObject(new byte[] {(byte)0xD0, (byte)0xCF, 0x11, (byte)0xE0, 1, 2, 3}, "hwp"));
		view(notice, docx).andExpect(status().isConflict());
		view(notice, hwp).andExpect(status().isConflict())
			.andExpect(jsonPath("$.error.details.viewStatus").value("NOT_SUPPORTED"));
		assertThat(previewState(hwp)).isEqualTo("NOT_SUPPORTED:null:0");

		FakeConverter converter = new FakeConverter();
		converter.ready = false;
		assertThat(worker(converter).runOnce()).isFalse();
		assertThat(previewState(docx)).isEqualTo("PENDING:DOCX:0");

		converter.ready = true;
		converter.next.add(Outcome.PERMANENT);
		assertThat(worker(converter).runOnce()).isTrue();
		assertThat(previewState(docx)).isEqualTo("FAILED:DOCX:1");
		assertThat(converter.formats).containsExactly(PreviewSourceFormat.DOCX);
	}

	@Test
	void 다른_버전_첨부나_품질_BLOCKED_공고의_첨부는_404() throws Exception {
		UUID notice = opportunity();
		UUID version = revision(notice, "NOT_READY");
		UUID other = document(revision(opportunity(), "NOT_READY"), "ntceSpecDocUrl1", "a.pdf",
			storedObject(PDF, "pdf"));
		view(notice, other).andExpect(status().isNotFound());

		UUID blockedNotice = opportunity();
		UUID blocked = document(revision(blockedNotice, "BLOCKED"), "ntceSpecDocUrl1", "a.pdf",
			storedObject(PDF, "pdf"));
		view(blockedNotice, blocked).andExpect(status().isNotFound());
		assertThat(version).isNotNull();
	}

    @Test
    @SuppressWarnings("unchecked")
    void HWP_과거미지원_재판별부터_SDK접수_PDF저장과_실제보기까지_연결된다() throws Exception {
        UUID notice=opportunity();UUID version=revision(notice,"NOT_READY");
        UUID object=storedObject(NoticeAttachmentFormatTest.hwp(0),"hwp");
        String sha="a".repeat(64);
        jdbc.update("UPDATE stored_object SET content_hash=? WHERE id=?",sha,object);
        UUID doc=document(version,"ntceSpecDocUrl1","과업.hwp",object);
        jdbc.update("UPDATE document SET content_hash=? WHERE id=?",sha,doc);
        previews.insertIfAbsent(doc,null);
        view(notice,doc).andExpect(status().isConflict());
        assertThat(previewState(doc)).isEqualTo("PENDING:HWP:0");
        var client=org.mockito.Mockito.mock(a509.sai42.integration.ai.parse.DocumentParseApiClient.class);
        var provider=org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(client);
        var nativePreview=new NoticeHwpNativePreview(provider,previews,storage,true,false);
        org.mockito.Mockito.when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(false,false));
        var converter=new FakeConverter();
        var worker=worker(converter);worker.hwpPreview(nativePreview);
        // 워커가 내려가 있으면 시도 횟수와 원문/파싱 상태를 보존한다.
        assertThat(worker.runOnce()).isTrue();
        assertThat(previewState(doc)).isEqualTo("PENDING:HWP:0");due(doc);
        org.mockito.Mockito.when(client.previewCapability()).thenReturn(new a509.sai42.integration.ai.parse.DocumentParseApiClient.PreviewCapability(true,false));
        var accepted=org.mockito.Mockito.mock(a509.sai42.integration.ai.parse.DocumentProcessContract.Accepted.class);
        org.mockito.Mockito.when(accepted.aiJobId()).thenReturn("apj-notice-preview");
        org.mockito.Mockito.when(client.submit(org.mockito.ArgumentMatchers.any())).thenReturn(accepted);
        assertThat(worker.runOnce()).isTrue();
        assertThat(previewState(doc)).isEqualTo("PENDING:HWP:0");
        assertThat(jdbc.queryForObject("SELECT native_ai_job_id FROM notice_document_preview WHERE document_id=?",String.class,doc))
            .isEqualTo("apj-notice-preview");
        org.mockito.Mockito.when(client.previewBytes("apj-notice-preview",sha)).thenReturn(PDF);
        due(doc);assertThat(worker.runOnce()).isTrue();
        assertThat(previewState(doc)).isEqualTo("READY:HWP:1");
        assertThat(converter.formats).isEmpty();
        view(notice,doc).andExpect(status().isOk()).andExpect(header().string("X-Document-Preview","converted"))
            .andExpect(content().bytes(PDF));
        access(notice).andExpect(jsonPath("$.data.attachments[0].viewStatus").value("CONVERSION_READY"));
        assertThat(jdbc.queryForObject("SELECT extraction_status FROM document WHERE id=?",String.class,doc)).isEqualTo("NOT_STARTED");
        // 늦은 작업자는 native 작업 id를 변경할 수 없다.
        var lost=new NoticeDocumentPreviewRepository.Claimed(doc,UUID.randomUUID(),NoticeAttachmentFormat.HWP,"unused",1);
        assertThat(previews.bindNativeJob(lost,"apj-late")).isFalse();
        assertThat(previews.rotateNativeJob(lost)).isFalse();
    }

	@Test
	void 수집된_범위_안_마감_전_공고의_HWP_HWPX는_보기_전에_대기열이_짧을_때만_미리_변환_대기로_넣는다() {
		UUID inScope = revision(opportunity(), "NOT_READY");
		inScope(inScope, Instant.now().plus(Duration.ofDays(3)));
		UUID hwp = document(inScope, "c-hwp", "입찰공고문.hwp", storedObject(new byte[]{1, 2, 3}, "hwp"));
		UUID hwpx = document(inScope, "c-hwpx", "제안요청서.hwpx", storedObject(new byte[]{4, 5, 6}, "hwpx"));
		UUID pdf = document(inScope, "c-pdf", "공고문.pdf", storedObject(PDF, "pdf"));
		UUID closed = revision(opportunity(), "NOT_READY");
		inScope(closed, Instant.now().minus(Duration.ofDays(1)));
		UUID closedHwp = document(closed, "c-hwp", "지난공고.hwp", storedObject(new byte[]{7, 8, 9}, "hwp"));
		UUID outOfScope = revision(opportunity(), "NOT_READY");
		UUID outHwp = document(outOfScope, "c-hwp", "범위밖.hwp", storedObject(new byte[]{9, 9, 9}, "hwp"));

		// 대기열이 이미 상한이면 넣지 않는다
		int queued = jdbc.queryForObject("SELECT count(*) FROM notice_document_preview WHERE preview_status IN ('PENDING', 'PROCESSING')",
			Integer.class);
		assertThat(previews.enqueueCollected(true, true, queued)).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_document_preview WHERE document_id = ?", Integer.class, hwp))
			.isZero();

		// HWP 변환기만 켜져 있으면 HWP만, 사무 문서 변환기도 켜지면 HWPX까지 넣는다
		previews.enqueueCollected(false, true, 100_000);
		assertThat(previewState(hwp)).isEqualTo("PENDING:HWP:0");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_document_preview WHERE document_id = ?", Integer.class, hwpx))
			.isZero();
		previews.enqueueCollected(true, true, 100_000);
		assertThat(previewState(hwpx)).isEqualTo("PENDING:HWPX:0");
		// PDF·마감 지난 공고·범위 밖 공고는 넣지 않는다
		for (UUID untouched : java.util.List.of(pdf, closedHwp, outHwp)) {
			assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_document_preview WHERE document_id = ?", Integer.class,
				untouched)).as(untouched.toString()).isZero();
		}
		// 이미 행이 있으면 다시 넣지 않는다
		jdbc.update("UPDATE notice_document_preview SET preview_status = 'FAILED' WHERE document_id IN (?, ?)", hwp, hwpx);
		previews.enqueueCollected(true, true, 100_000);
		assertThat(previewState(hwp)).startsWith("FAILED");
	}

	/** 서비스 범위 안 분류와 대표 마감(입찰 마감)을 붙인다. */
	private void inScope(UUID revisionId, Instant closesAt) {
		jdbc.update("""
			INSERT INTO opportunity_classifications(id, opportunity_revision_id, scope_status, business_field_codes_json,
			    classification_reason, basis_refs_json, rules_version, canonical_path)
			VALUES (?, ?, 'IN_SERVICE_SCOPE', '[]'::jsonb, 'test', '[]'::jsonb, 'scope-rules/v1+tech-fields/V202611031500_02', '/classification')
			""", IdGenerator.newId(), revisionId);
		jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    ends_at, timezone_name, is_required, requirement_policy_version, source_field, canonical_path,
			    schedule_raw, interpretation_status)
			VALUES (?, ?, 'schedule/BID_CLOSE', 'bidClseDt', 'APPLICATION', ?, 'Asia/Seoul', true,
			        'notice-deadline/v1', '/bidClseDt', '/schedule/BID_CLOSE', '2026-12-01 10:00:00', 'SUCCEEDED')
			""", IdGenerator.newId(), revisionId, Timestamp.from(closesAt));
	}

	// ---- 도우미 ----

	private NoticeAttachmentPreviewWorker worker(PdfPreviewConverter converter) {
		StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("converter", converter));
		return new NoticeAttachmentPreviewWorker(beans.getBeanProvider(PdfPreviewConverter.class), previews, jdbc,
			storage, transactions, 3, Duration.ofMinutes(10), Duration.ofMinutes(1), Duration.ofSeconds(30));
	}

	private void due(UUID documentId) {
		jdbc.update("UPDATE notice_document_preview SET next_attempt_at = now() - interval '1 second' "
			+ "WHERE document_id = ?", documentId);
	}

	private String previewState(UUID documentId) {
		return jdbc.queryForObject("""
			SELECT preview_status || ':' || COALESCE(source_format, 'null') || ':' || attempt_count
			FROM notice_document_preview WHERE document_id = ?
			""", String.class, documentId);
	}

	private ResultActions view(UUID notice, UUID document) throws Exception {
		return mockMvc.perform(get(CONTENT, notice, document).header(DevAuthenticationFilter.HEADER, user.toString()));
	}

	private ResultActions access(UUID notice) throws Exception {
		return mockMvc.perform(get(ACCESS, notice).header(DevAuthenticationFilter.HEADER, user.toString()))
			.andExpect(status().isOk());
	}

	private UUID opportunity() {
		UUID id = IdGenerator.newId();
		String key = "R26PV" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, key, Timestamp.from(T), Timestamp.from(T), key);
		return id;
	}

	private UUID revision(UUID opportunityId, String overall) {
		UUID id = IdGenerator.newId();
		String review = "BLOCKED".equals(overall) ? "REJECTED" : "UNREVIEWED";
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '보기 테스트', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        CAST(? AS jsonb), ?, 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunityId, "in-" + id, "cn-" + id,
			"{\"collection_status\":\"SUCCEEDED\",\"extraction_status\":\"NOT_STARTED\",\"normalization_status\":\"NOT_STARTED\",\"review_status\":\"" + review + "\"}",
			overall, Timestamp.from(T));
		return id;
	}

	private UUID storedObject(byte[] bytes, String extension) {
		UUID id = IdGenerator.newId();
		String key = FileStorage.newKey(StorageArea.NOTICE_ATTACHMENTS, extension);
		storage.store(StorageArea.NOTICE_ATTACHMENTS, key, new ByteArrayInputStream(bytes), "application/octet-stream");
		jdbc.update("""
			INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class,
			                           storage_uri, mime_type)
			VALUES (?, ?, 'SHA-256', ?, 'STORED', 'notice-attachment-v1', ?, 'application/octet-stream')
			""", id, a509.sai42.common.idempotency.RequestHasher.sha256(bytes), bytes.length, "notice-attachments/" + key);
		return id;
	}

	private UUID document(UUID revisionId, String key, String name, UUID objectId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, stored_object_id,
			                      content_hash)
			VALUES (?, ?, ?, 'SPECIFICATION_ATTACHMENT', ?, 'https://www.g2b.go.kr/f', '[]'::jsonb, 'DOWNLOADED',
			        'NOT_STARTED', 'ACTIVE', ?, ?)
			""", id, revisionId, key, name, objectId,jdbc.queryForObject("SELECT content_hash FROM stored_object WHERE id=?",String.class,objectId));
		return id;
	}

	@Test
	void 선점후_원본객체가_바뀌면_PDF의_원본해시를_기록하지_않는다() throws Exception {
		UUID notice=opportunity(),version=revision(notice,"NOT_READY");
		UUID doc=document(version,"changed-source","source.hwpx",storedObject(new byte[]{1,2,3},"hwpx"));
		previews.insertIfAbsent(doc,NoticeAttachmentFormat.HWPX);
		var claim=transactions.execute(status->previews.claimDue(Duration.ofMinutes(1),3)).orElseThrow();
		assertThat(claim.documentId()).isEqualTo(doc);
		UUID changed=storedObject(new byte[]{4,5,6},"hwpx"),pdf=storedObject(PDF,"pdf");
		jdbc.update("UPDATE document SET stored_object_id=?,content_hash=(SELECT content_hash FROM stored_object WHERE id=?) WHERE id=?",changed,changed,doc);
		Boolean completed=transactions.execute(status->previews.complete(claim,pdf));
		assertThat(completed).isFalse();
		assertThat(jdbc.queryForObject("SELECT source_sha256 FROM notice_document_preview WHERE document_id=?",String.class,doc)).isNull();
	}

	private static byte[] docx() throws IOException {
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
			zip.putNextEntry(new java.util.zip.ZipEntry("word/document.xml"));
			zip.write('x');
			zip.closeEntry();
		}
		return out.toByteArray();
	}

	/** 결과를 차례로 돌려주는 변환기 대역. OK면 고정 PDF 임시 파일을 만든다. */
	static final class FakeConverter implements PdfPreviewConverter {

		static final byte[] OUTPUT = "%PDF-1.4\n변환본".getBytes(StandardCharsets.UTF_8);
		final Deque<Outcome> next = new ArrayDeque<>();
		final java.util.List<PreviewSourceFormat> formats = new java.util.ArrayList<>();
		boolean ready = true;

		@Override
		public boolean ready() {
			return ready;
		}

		@Override
		public PreviewResult convert(InputStream source, PreviewSourceFormat format) {
			formats.add(format);
			Outcome outcome = next.isEmpty() ? Outcome.OK : next.poll();
			if (outcome != Outcome.OK) {
				return PreviewResult.of(outcome);
			}
			try {
				source.readAllBytes();
				Path dir = Files.createTempDirectory("notice-preview-test");
				Path pdf = Files.write(dir.resolve("out.pdf"), OUTPUT);
				return PreviewResult.ok(pdf, dir);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
		}
	}
}
