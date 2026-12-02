package a509.sai42.notice.fixedinput;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.analysis.input.StoredNoticeAssessmentDocumentSource.StoredDocument;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.attachment.NoticeDocumentPreviewRepository;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.quality.NoticeQualityPolicy;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.quality.QualityTransitionService.Actor;
import a509.sai42.notice.quality.QualityTransitionService.Reason;
import a509.sai42.notice.structuring.InputSelectionAutoRule;
import a509.sai42.notice.structuring.NoticeAdoptionService;
import a509.sai42.notice.structuring.NoticeResultSetStore;
import a509.sai42.notice.structuring.NoticeResultSetStore.Area;
import a509.sai42.notice.structuring.NoticeResultSetStore.Input;
import a509.sai42.notice.structuring.NoticeResultSetStore.InputRef;
import a509.sai42.notice.structuring.NoticeResultSetStore.Outcome;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.notice.structuring.PostprocessRequest;
import a509.sai42.notice.structuring.ReviewAggregationAutoRule;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE3 3단계 추출용 고정 문서 목록 포트를 실제 채택 체인으로 확인한다(BE3 11-11 요청).
 */
@IntegrationTest
class NoticeFixedDocumentPortAdapterTest {

	private static final Instant T = Instant.parse("2026-11-11T05:00:00Z");
	private static final String FILE = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";
	private static final String SEAL_SCHEMA = "notice-result-set-seal/v2";

	@Autowired
	NoticeFixedDocumentPortAdapter port;

	@Autowired
	InputSelectionAutoRule s1Rule;

	@Autowired
	ReviewAggregationAutoRule s2Rule;

	@Autowired
	NoticeAdoptionService adoption;

	@Autowired
	NoticeResultSetStore store;

	@Autowired
	NoticeParseResultStore parseStore;

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	QualityTransitionService transitions;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	NoticeDocumentPreviewRepository previews;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void hwp와_hwpx는_고정파싱과_READY_PDF가_모두_있을때만_연결한다() {
		for(String format:List.of("HWP","HWPX")) {
			UUID revision=adoptedRevision(List.of(new Area("TASK","SUCCEEDED",1)),format);
			UUID bundle=bundle(revision);
			assertThat(port.findAuthorizedFixedDocuments(revision,bundle,1)).isEmpty();
			UUID document=jdbc.queryForObject("SELECT id FROM document WHERE opportunity_revision_id=?",UUID.class,revision);
			UUID pdf=IdGenerator.newId();
			jdbc.update("""
			 INSERT INTO stored_object(id,storage_uri,content_hash,hash_algorithm,byte_size,mime_type,storage_status,retention_class)
			 VALUES(?,? ,?,'SHA-256',100,'application/pdf','STORED','notice-attachment-preview-v1')
			 """,pdf,"notice-attachments/2026/11/"+UUID.randomUUID()+".pdf","d".repeat(64));
			jdbc.update("INSERT INTO notice_document_preview(document_id,source_format,preview_status,stored_object_id) VALUES(?,?,'READY',?)",document,format,pdf);
			assertThat(port.findAuthorizedFixedDocuments(revision,bundle,1)).isEmpty(); // Legacy preview: unknown source hash.
			jdbc.update("UPDATE notice_document_preview SET source_sha256=? WHERE document_id=?",FILE,document);
			var fixed=port.findAuthorizedFixedDocuments(revision,bundle,1);
			assertThat(fixed).hasSize(1);var doc=fixed.getFirst();
			assertThat(doc.mimeType()).isEqualTo("application/pdf");assertThat(doc.sha256()).isEqualTo("d".repeat(64));
			assertThat(doc.parsed().originalSha256()).isEqualTo(FILE);assertThat(doc.parsed().pdfObjectId()).isEqualTo(pdf);
			String originalBody=jdbc.queryForObject("SELECT body_text FROM notice_document_parse_body WHERE parse_result_id=?",String.class,doc.parsed().parseResultId());
			Long objectsBefore=jdbc.queryForObject("SELECT count(*) FROM stored_object",Long.class);
			assertThat(port.findAuthorizedFixedDocuments(revision,bundle,1)).hasSize(1);
			assertThat(jdbc.queryForObject("SELECT count(*) FROM stored_object",Long.class)).isEqualTo(objectsBefore);
			assertThat(jdbc.queryForObject("SELECT body_text FROM notice_document_parse_body WHERE parse_result_id=?",String.class,doc.parsed().parseResultId())).isEqualTo(originalBody);
			jdbc.update("UPDATE notice_document_preview SET source_sha256=? WHERE document_id=?","e".repeat(64),document);
			assertThat(port.findAuthorizedFixedDocuments(revision,bundle,1)).isEmpty();
			jdbc.update("UPDATE notice_document_preview SET source_sha256=? WHERE document_id=?",FILE,document);
			jdbc.update("UPDATE stored_object SET expires_at=now()-interval '1 minute' WHERE id=?",pdf);
			assertThat(port.findAuthorizedFixedDocuments(revision,bundle,1)).isEmpty();
		}
	}

	@Test
	void 채택된_hwp와_hwpx는_보기_전에_변환_대기로_넣고_변환기가_쉬면_넣지_않는다() {
		UUID hwp = documentOf(adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)), "HWP"));
		UUID hwpx = documentOf(adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)), "HWPX"));
		UUID pdf = documentOf(adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1))));

		// HWP 변환기만 쉬는 중이면 HWPX만 넣는다
		previews.enqueueAdopted(true, false);
		assertThat(preview(hwp)).isNull();
		assertThat(preview(hwpx)).containsEntry("preview_status", "PENDING").containsEntry("source_format", "HWPX");

		previews.enqueueAdopted(true, true);
		assertThat(preview(hwp)).containsEntry("preview_status", "PENDING").containsEntry("source_format", "HWP");
		// PDF 첨부는 변환 대상이 아니다
		assertThat(preview(pdf)).isNull();

		// 다시 불러도 중복 접수하거나 이미 있는 행을 바꾸지 않는다
		jdbc.update("UPDATE notice_document_preview SET attempt_count = 2, last_error_code = 'X' WHERE document_id = ?", hwp);
		previews.enqueueAdopted(true, true);
		assertThat(preview(hwp)).containsEntry("attempt_count", 2).containsEntry("last_error_code", "X");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_document_preview WHERE document_id = ?", Long.class, hwp))
			.isEqualTo(1L);

		// 변환기가 모두 쉬면 아무것도 하지 않는다
		UUID idle = documentOf(adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)), "HWP"));
		assertThat(previews.enqueueAdopted(false, false).inserted()).isZero();
		assertThat(preview(idle)).isNull();
	}

	@Test
	void 원본_해시_없는_옛_READY만_다시_변환_대기로_돌리고_기존_PDF는_지우지_않는다() {
		UUID legacy = documentOf(adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)), "HWP"));
		UUID verified = documentOf(adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)), "HWP"));
		UUID running = documentOf(adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)), "HWP"));
		UUID failed = documentOf(adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)), "HWP"));
		UUID oldPdf = readyPreview(legacy, null);
		readyPreview(verified, FILE);
		jdbc.update("""
			INSERT INTO notice_document_preview(document_id, source_format, preview_status, attempt_count, lease_token, lease_expires_at)
			VALUES (?, 'HWP', 'PROCESSING', 1, gen_random_uuid(), now() + interval '10 minutes')""", running);
		jdbc.update("INSERT INTO notice_document_preview(document_id, source_format, preview_status, attempt_count) VALUES (?, 'HWP', 'FAILED', 3)", failed);
		jdbc.update("UPDATE notice_document_preview SET native_ai_job_id = 'old-job', attempt_count = 1 WHERE document_id = ?", legacy);
		UUID oldRequest = jdbc.queryForObject("SELECT native_request_id FROM notice_document_preview WHERE document_id = ?",
			UUID.class, legacy);
		Map<String, Object> runningBefore = preview(running);

		// HWP 변환기가 쉬면 READY를 되돌리지 않는다(보기만 막히지 않게)
		previews.enqueueAdopted(true, false);
		assertThat(preview(legacy)).containsEntry("preview_status", "READY").containsEntry("stored_object_id", oldPdf);

		var result = previews.enqueueAdopted(true, true);
		assertThat(result.detached()).contains(oldPdf);
		Map<String, Object> requeued = preview(legacy);
		assertThat(requeued).containsEntry("preview_status", "PENDING").containsEntry("attempt_count", 0);
		assertThat(requeued.get("stored_object_id")).isNull();
		assertThat(requeued.get("source_sha256")).isNull();
		assertThat(requeued.get("native_ai_job_id")).isNull();
		assertThat(requeued.get("native_request_id")).isNotEqualTo(oldRequest);
		// 기존 변환본 PDF는 지우지 않는다
		assertThat(jdbc.queryForObject("SELECT storage_status FROM stored_object WHERE id = ?", String.class, oldPdf))
			.isEqualTo("STORED");
		// 원본 해시가 있는 READY·진행 중·실패 행은 그대로
		assertThat(preview(verified)).containsEntry("preview_status", "READY").containsEntry("source_sha256", FILE);
		assertThat(preview(running)).isEqualTo(runningBefore);
		assertThat(preview(failed)).containsEntry("preview_status", "FAILED").containsEntry("attempt_count", 3);
	}

	@Test
	void 채택_묶음_S1의_필수_문서를_저장_키와_해시까지_돌려준다() {
		UUID revision = adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)));
		Map<String, Object> expected = jdbc.queryForMap("""
			SELECT d.id, d.document_role, o.storage_uri, o.byte_size, o.mime_type FROM document d
			JOIN stored_object o ON o.id = d.stored_object_id WHERE d.opportunity_revision_id = ?""", revision);

		UUID bundle = bundle(revision);

		// BE3 시그니처(버전·묶음·세대) 기준. 1인자(현재 채택) 메서드는 BE3 변경 때 지워지므로 시험은 3인자만 쓴다
		List<StoredDocument> docs = port.findAuthorizedFixedDocuments(revision, bundle, 1);

		assertThat(docs).hasSize(1);
		StoredDocument doc = docs.getFirst();
		assertThat(doc.documentId()).isEqualTo(expected.get("id"));
		assertThat(doc.noticeVersionId()).isEqualTo(revision);
		assertThat(doc.role()).isEqualTo("SPECIFICATION_ATTACHMENT");
		assertThat(doc.sha256()).isEqualTo(FILE);
		assertThat(doc.byteSize()).isEqualTo(2494L);
		assertThat(doc.mimeType()).isEqualTo("application/pdf");
		// 영역 접두사를 뗀 저장 키
		assertThat("notice-attachments/" + doc.storageKey()).isEqualTo(expected.get("storage_uri"));
		assertThat(doc.storageKey()).doesNotStartWith("notice-attachments/");

		// 묶음·세대 기준: 이력의 그 세대가 그 묶음일 때만
		assertThat(port.findAuthorizedFixedDocuments(revision, bundle, 2)).isEmpty();
		assertThat(port.findAuthorizedFixedDocuments(revision, UUID.randomUUID(), 1)).isEmpty();
	}

	@Test
	void 채택이_없거나_문서_저장_객체가_쓸_수_없으면_빈_목록이다() {
		// 없는 버전·채택 안 된 버전
		assertThat(port.findAuthorizedFixedDocuments(UUID.randomUUID(), UUID.randomUUID(), 1)).isEmpty();
		UUID notAdopted = revision();
		document(notAdopted);
		assertThat(port.findAuthorizedFixedDocuments(notAdopted, UUID.randomUUID(), 1)).isEmpty();

		UUID expired = adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)));
		jdbc.update("""
			UPDATE stored_object SET expires_at = ? WHERE id = (SELECT stored_object_id FROM document WHERE opportunity_revision_id = ?)""",
			Timestamp.from(Instant.now().minusSeconds(60)), expired);
		assertThat(port.findAuthorizedFixedDocuments(expired, bundle(expired), 1)).isEmpty();

		UUID deleted = adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)));
		UUID deletedBundle = bundle(deleted);
		jdbc.update("UPDATE document SET document_status = 'DELETED', deleted_at = now() WHERE opportunity_revision_id = ?",
			deleted);
		assertThat(port.findAuthorizedFixedDocuments(deleted, deletedBundle, 1)).isEmpty();
	}

	private UUID bundle(UUID revision) {
		return jdbc.queryForObject("SELECT adoption_bundle_id FROM notice_adoption_pointer WHERE opportunity_revision_id = ?",
			UUID.class, revision);
	}

	// ---- 도우미: 문서 파싱 → S1 → 시도 → R(봉인 v2) → S2 → 묶음 → 채택 ----

	private UUID adoptedRevision(List<Area> areas) {
		return adoptedRevision(areas,"PDF");
	}

	private UUID adoptedRevision(List<Area> areas,String format) {
		UUID revision = revision();
		UUID doc = document(revision);
		parse(revision, doc,format);
		var s1 = s1Rule.select(revision);
		assertThat(s1.selected()).isTrue();
		List<Map<String, Object>> items = jdbc.queryForList("""
			SELECT input_key, content_fingerprint FROM notice_input_selection_item WHERE input_selection_id = ?""",
			s1.inputSelectionId());
		String key = (String) items.getFirst().get("input_key");
		var attempt = store.startAttempt(revision, "structuring/v2", List.of(new InputRef(key, FILE)), T);
		assertThat(store.markProcessing(attempt.runId(), "job-" + attempt.runId(), T)).isTrue();
		Map<String, Object> parse = jdbc.queryForMap(
			"SELECT id, document_id FROM notice_document_parse_result WHERE parse_result_id = ?", key.substring(6));
		UUID set = store.open(revision, attempt.runId(), new SetSpec("AI_STRUCTURING", "ai-1", "postprocess/v2",
				Map.of("pipeline", "p1"), "res-" + attempt.runId(), "a".repeat(64)),
			List.of(new Input(key, "DOCUMENT", (UUID) parse.get("document_id"), (UUID) parse.get("id"), null, FILE, Map.of())));
		Map<String, Object> scope = new LinkedHashMap<>();
		scope.put("parseResultId", key.substring(6));
		scope.put("contentFingerprint", FILE);
		scope.put("requiredAreas", PostprocessRequest.AREAS);
		store.storeItems(set, List.of(new Outcome(key, "PROCESSED", true, scope)), areas, List.of());
		store.seal(set, "c-" + set, SEAL_SCHEMA);
		var s2 = s2Rule.aggregate(revision, s1.inputSelectionId(), set, Map.of());
		assertThat(s2.adopted()).isTrue();
		UUID bundle = adoption.bundle(revision, s2.reviewSnapshotId(), null, null, "NOT_READY");
		adoption.adopt(revision, bundle, "SYSTEM", "test", "INITIAL", T);
		return revision;
	}

	private UUID documentOf(UUID revision) {
		return jdbc.queryForObject("SELECT id FROM document WHERE opportunity_revision_id = ?", UUID.class, revision);
	}

	private Map<String, Object> preview(UUID document) {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT preview_status, source_format, stored_object_id, source_sha256, attempt_count, last_error_code,
			       lease_token, native_ai_job_id, native_request_id
			FROM notice_document_preview WHERE document_id = ?""", document);
		return rows.isEmpty() ? null : rows.getFirst();
	}

	/** 변환본 PDF(007)를 붙인 READY 행. */
	private UUID readyPreview(UUID document, String sourceSha256) {
		UUID pdf = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO stored_object(id, storage_uri, content_hash, hash_algorithm, byte_size, mime_type, storage_status, retention_class)
			VALUES (?, ?, ?, 'SHA-256', 100, 'application/pdf', 'STORED', 'notice-attachment-preview-v1')""",
			pdf, "notice-attachments/2026/11/" + UUID.randomUUID() + ".pdf", "d".repeat(64));
		jdbc.update("""
			INSERT INTO notice_document_preview(document_id, source_format, preview_status, stored_object_id, source_sha256)
			VALUES (?, 'HWP', 'READY', ?, ?)""", document, pdf, sourceSha256);
		return pdf;
	}

	private long seq(UUID revision) {
		return jdbc.queryForObject("SELECT current_transition_seq FROM opportunity_revision WHERE id = ?", Long.class, revision);
	}

	private void parse(UUID revision, UUID document) {
		parse(revision,document,"PDF");
	}

	private void parse(UUID revision, UUID document,String format) {
		UUID run = recorder.start(revision, document, 1, FILE, "test-policy", T).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, T, T.plus(Duration.ofMinutes(5)))).isTrue();
		String prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
		Map<String, Object> block = new LinkedHashMap<>();
		block.put("blockId", "b-0001");
		block.put("order", 1);
		block.put("kind", "TEXT");
		block.put("locationKind", "PDF_BLOCK");
		block.put("location", Map.of("page", 1, "block", 1));
		block.put("text", "입찰 참가자격");
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseResultId", prs);
		parsed.put("documentId",document.toString());
		parsed.put("blocksSha256","b".repeat(64));
		parsed.put("fileSha256", FILE);
		parsed.put("documentStatus", "PARSED");
		parsed.put("coverage", Map.of("state", "COMPLETE", "missingUnits", List.of(), "reasons", List.of()));
		parsed.put("blocks", List.of(block));
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", job);
		envelope.put("file", Map.of("sha256", FILE, "detectedFormat", format));
		envelope.put("parsedDocument", parsed);
		byte[] raw = jsonMapper.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		parseStore.accept(run, new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARSED, "COMPLETE", "a".repeat(64),
			"pipe-1", "b".repeat(64)), null);
		jdbc.update("UPDATE document SET extraction_status = 'SUCCEEDED' WHERE id = ?", document);
	}

	private UUID document(UUID revision) {
		UUID object = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class,
			                           storage_uri, mime_type)
			VALUES (?, ?, 'SHA-256', 2494, 'STORED', 'notice-attachment-v1', ?, 'application/pdf')
			""", object, FILE, "notice-attachments/2026/11/" + UUID.randomUUID() + ".pdf");
		UUID document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, stored_object_id,
			                      content_hash)
			VALUES (?, ?, ?, 'SPECIFICATION_ATTACHMENT', '제안요청서.pdf', 'https://www.g2b.go.kr/f',
			        '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE', ?, ?)
			""", document, revision, "ntceSpecDocUrl" + UUID.randomUUID().toString().substring(0, 6), object, FILE);
		return document;
	}

	/** 공고 확정 버전 + seq=1 초기 015(수집 SUCCEEDED, 추출·정규화 NOT_STARTED, 검수 UNREVIEWED). */
	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26AA" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		QualityState quality = NoticeQualityPolicy.withStages("SUCCEEDED", "NOT_STARTED", "NOT_STARTED", "UNREVIEWED");
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '자동 승인 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        CAST(? AS jsonb), ?, 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, jsonMapper.writeValueAsString(quality.stateJson()),
			quality.overallStatus(), Timestamp.from(T));
		tx.executeWithoutResult(status -> transitions.recordInitial(id, quality, new Actor(Actor.Type.SYSTEM, "test"),
			new Reason("TEST", "초기"), NoticeQualityPolicy.VERSION, T));
		return id;
	}
}
