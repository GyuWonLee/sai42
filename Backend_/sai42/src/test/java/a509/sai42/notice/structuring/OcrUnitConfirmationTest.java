package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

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
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.parse.OcrUnitConfirmationService;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/** OCR 미검증 쪽 사람 확인(V202611141600_02)을 실제 DB로 확인한다. 확인만 문서를 완전히 읽은 것으로 바꾸고, 다른 누락은 덮지 않는다. */
@IntegrationTest
class OcrUnitConfirmationTest {

	private static final Instant T = Instant.parse("2026-11-14T02:00:00Z");
	private static final String FILE = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";
	private static final String OCR = "OCR_TEXT_UNVERIFIED";

	@Autowired InputSelectionAutoRule rule;
	@Autowired NoticeParseResultStore parseStore;
	@Autowired DocumentProcessingRunRecorder recorder;
	@Autowired JdbcTemplate jdbc;
	@Autowired NamedParameterJdbcTemplate named;
	@Autowired JsonMapper jsonMapper;

	record Parsed(UUID document, UUID parseId) {}

	@Test
	void 모든_OCR_미검증_쪽을_운영자가_확인해야만_입력_보류가_풀린다() {
		UUID revision = revision();
		Parsed p = parse(revision, null, Map.of(OCR, List.of("page:2", "page:3")));
		assertThat(status(p.document())).isEqualTo("PARTIAL");
		assertThat(rule.evaluate(revision).holdReason()).isEqualTo("DOCUMENT_PARSE_PARTIAL");

		assertThat(confirm(p, "page:2")).isEqualTo("UNIT_CONFIRMED");
		assertThat(confirm(p, "page:2")).isEqualTo("ALREADY_CONFIRMED");
		assertThat(rule.evaluate(revision).holdReason()).isEqualTo("DOCUMENT_PARSE_PARTIAL");
		assertThat(confirmed(p)).isFalse();

		assertThat(confirm(p, "page:3")).isEqualTo("DOCUMENT_CONFIRMED");
		assertThat(confirmed(p)).isTrue();
		assertThat(status(p.document())).isEqualTo("SUCCEEDED");
		assertThat(rule.evaluate(revision).holdReason()).isNull();
		// 저장된 파싱 결과 자체는 바꾸지 않는다
		assertThat(jdbc.queryForObject("SELECT coverage_state || '/' || document_status FROM notice_document_parse_result WHERE id = ?",
			String.class, p.parseId())).isEqualTo("PARTIAL/PARTIAL");
	}

	@Test
	void 다른_누락_사유가_섞이면_확인할_수_없고_보류가_유지된다() {
		UUID revision = revision();
		Map<String, List<String>> reasons = new LinkedHashMap<>();
		reasons.put("LARGE_IMAGE_NOT_READ", List.of("page:4"));
		reasons.put(OCR, List.of("page:2"));
		Parsed p = parse(revision, null, reasons);
		assertThatThrownBy(() -> confirm(p, "page:2")).hasMessageContaining("OCR 미검증만 남은 부분 파싱 결과가 아닙니다");
		assertThat(confirmed(p)).isFalse();
		assertThat(rule.evaluate(revision).holdReason()).isEqualTo("DOCUMENT_PARSE_PARTIAL");
	}

	@Test
	void 사유_목록에_없는_누락_쪽이_있으면_전부_확인해도_완료로_보지_않는다() {
		UUID revision = revision();
		Parsed p = parse(revision, null, Map.of(OCR, List.of("page:2")), List.of("page:9"));
		assertThat(confirm(p, "page:2")).isEqualTo("UNIT_CONFIRMED");
		assertThatThrownBy(() -> confirm(p, "page:9")).hasMessageContaining("OCR 미검증 누락 쪽이 아닙니다");
		assertThat(confirmed(p)).isFalse();
		assertThat(rule.evaluate(revision).holdReason()).isEqualTo("DOCUMENT_PARSE_PARTIAL");
	}


	@Test
	void 누락이_아닌_쪽이나_현재가_아닌_파싱_결과는_거절한다() {
		UUID revision = revision();
		Parsed old = parse(revision, null, Map.of(OCR, List.of("page:2")));
		assertThatThrownBy(() -> confirm(old, "page:9")).hasMessageContaining("OCR 미검증 누락 쪽이 아닙니다");
		assertThatThrownBy(() -> confirm(old, "page:x")).hasMessageContaining("OCR 미검증 누락 쪽이 아닙니다");
		Parsed newer = parse(revision, old.document(), Map.of(OCR, List.of("page:2")));
		assertThatThrownBy(() -> confirm(old, "page:2")).hasMessageContaining("문서의 현재 파싱 결과가 아닙니다");
		assertThat(confirm(newer, "page:2")).isEqualTo("DOCUMENT_CONFIRMED");
	}

	@Test
	void 새_파싱_결과에는_확인이_이월되지_않는다() {
		UUID revision = revision();
		Parsed first = parse(revision, null, Map.of(OCR, List.of("page:2")));
		assertThat(confirm(first, "page:2")).isEqualTo("DOCUMENT_CONFIRMED");
		assertThat(rule.evaluate(revision).holdReason()).isNull();
		Parsed second = parse(revision, first.document(), Map.of(OCR, List.of("page:2")));
		assertThat(status(second.document())).isEqualTo("PARTIAL");
		assertThat(confirmed(second)).isFalse();
		assertThat(rule.evaluate(revision).holdReason()).isEqualTo("DOCUMENT_PARSE_PARTIAL");
	}

	@Test
	void 확인_기록은_바꾸거나_지울_수_없다() {
		Parsed p = parse(revision(), null, Map.of(OCR, List.of("page:2", "page:3")));
		confirm(p, "page:2");
		assertThatThrownBy(() -> jdbc.update("UPDATE notice_parse_unit_confirmation SET note = 'x' WHERE parse_result_id = ?", p.parseId()))
			.rootCause().hasMessageContaining("바꾸거나 지울 수 없습니다");
		assertThatThrownBy(() -> jdbc.update("DELETE FROM notice_parse_unit_confirmation WHERE parse_result_id = ?", p.parseId()))
			.rootCause().hasMessageContaining("바꾸거나 지울 수 없습니다");
	}

	@Test
	void 앱_역할은_확인_기록을_직접_쓰지_못하고_확인_함수만_실행한다() {
		String role = "ocr_app_" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.execute("CREATE ROLE " + role);
		jdbc.execute("GRANT ALL ON notice_parse_unit_confirmation TO " + role);
		jdbc.queryForObject("SELECT fn_be2_restrict_ocr_confirmation_privileges(?::name)", Object.class, role);
		assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, 'notice_parse_unit_confirmation', 'INSERT')", Boolean.class, role)).isFalse();
		assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, 'notice_parse_unit_confirmation', 'SELECT')", Boolean.class, role)).isTrue();
		assertThat(jdbc.queryForObject("SELECT has_function_privilege(?, 'fn_be2_confirm_ocr_unit(uuid,uuid,text,uuid,text)', 'EXECUTE')",
			Boolean.class, role)).isTrue();
		assertThat(jdbc.queryForObject("SELECT has_function_privilege('public', 'fn_be2_confirm_ocr_unit(uuid,uuid,text,uuid,text)', 'EXECUTE')",
			Boolean.class)).isFalse();
	}

	@Test
	void 운영자_서비스는_기본_꺼짐이고_운영자만_대조_글자와_함께_확인한다() {
		UUID operator = UUID.randomUUID();
		MembershipQueryService memberships = mock(MembershipQueryService.class);
		Parsed p = parse(revision(), null, Map.of(OCR, List.of("page:2")));
		var off = new OcrUnitConfirmationService(false, memberships, named);
		assertThatThrownBy(() -> off.overview(operator, p.document())).isInstanceOf(BusinessException.class);

		var on = new OcrUnitConfirmationService(true, memberships, named);
		var overview = on.overview(operator, p.document());
		assertThat(overview.eligible()).isTrue();
		assertThat(overview.documentConfirmed()).isFalse();
		assertThat(overview.units()).singleElement().satisfies(u -> {
			assertThat(u.unit()).isEqualTo("page:2");
			assertThat(u.confirmed()).isFalse();
			assertThat(u.ocrText()).isEqualTo("과업 기능 목록 표");
		});
		var result = on.confirm(operator, p.document(), new OcrUnitConfirmationService.Request(p.parseId(), "page:2", "원본 5쪽과 대조"));
		assertThat(result.documentConfirmed()).isTrue();
		assertThat(on.overview(operator, p.document()).documentConfirmed()).isTrue();
		assertThat(jdbc.queryForObject("SELECT confirmed_by FROM notice_parse_unit_confirmation WHERE parse_result_id = ?", UUID.class,
			p.parseId())).isEqualTo(operator);

		UUID stranger = UUID.randomUUID();
		doThrow(new IllegalStateException("not operator")).when(memberships).requireOperator(stranger);
		assertThatThrownBy(() -> on.confirm(stranger, p.document(), new OcrUnitConfirmationService.Request(p.parseId(), "page:2", "x")))
			.hasMessageContaining("not operator");
		assertThatThrownBy(() -> on.confirm(operator, p.document(), new OcrUnitConfirmationService.Request(p.parseId(), "page:2", " ")))
			.isInstanceOf(BusinessException.class);
	}

	// ---- 도우미 ----

	private String confirm(Parsed p, String unit) {
		return jdbc.queryForObject("SELECT fn_be2_confirm_ocr_unit(?, ?, ?, ?, ?)", String.class, p.document(), p.parseId(), unit,
			UUID.randomUUID(), "원본과 대조");
	}

	private boolean confirmed(Parsed p) {
		return Boolean.TRUE.equals(jdbc.queryForObject("SELECT fn_be2_parse_ocr_confirmed(?)", Boolean.class, p.parseId()));
	}

	private String status(UUID document) {
		return jdbc.queryForObject("SELECT extraction_status FROM document WHERE id = ?", String.class, document);
	}

	/** reasons: 누락 사유 코드 → 쪽 단위. 기존 문서가 있으면 그 문서의 더 새로운 파싱 결과를 넣는다. */
	private Parsed parse(UUID revision, UUID existing, Map<String, List<String>> reasons) {
		return parse(revision, existing, reasons, List.of());
	}

	private Parsed parse(UUID revision, UUID existing, Map<String, List<String>> reasons, List<String> extraMissing) {
		UUID document = existing != null ? existing : document(revision);
		int attempt = existing == null ? 1 : jdbc.queryForObject("SELECT count(*) FROM processing_run WHERE document_id = ?", Integer.class, document) + 1;
		Instant at = T.plus(Duration.ofMinutes(attempt));
		UUID run = recorder.start(revision, document, attempt, FILE, "test-policy", at).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, at, at.plus(Duration.ofMinutes(1)))).isTrue();
		String prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
		parseStore.accept(run, parsed(prs, job, reasons, extraMissing), null);
		UUID parseId = jdbc.queryForObject("SELECT id FROM notice_document_parse_result WHERE parse_result_id = ?", UUID.class, prs);
		return new Parsed(document, parseId);
	}

	private VerifiedResult parsed(String prs, String job, Map<String, List<String>> reasons, List<String> extraMissing) {
		Map<String, Object> text = new LinkedHashMap<>();
		text.put("blockId", "b-0001");
		text.put("order", 1);
		text.put("kind", "TEXT");
		text.put("locationKind", "PDF_BLOCK");
		text.put("location", Map.of("page", 1, "block", 1));
		text.put("text", "입찰 참가자격");
		Map<String, Object> ocr = new LinkedHashMap<>();
		ocr.put("blockId", "b-0002");
		ocr.put("order", 2);
		ocr.put("kind", "TEXT");
		ocr.put("locationKind", "PDF_OCR_LINE");
		ocr.put("location", Map.of("page", 2, "line", 1));
		ocr.put("text", "과업 기능 목록 표");
		List<String> missing = java.util.stream.Stream.concat(reasons.values().stream().flatMap(List::stream), extraMissing.stream()).distinct().toList();
		List<Map<String, Object>> reasonList = reasons.entrySet().stream()
			.map(e -> Map.<String, Object>of("code", e.getKey(), "units", e.getValue())).toList();
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseResultId", prs);
		parsed.put("fileSha256", FILE);
		parsed.put("documentStatus", "PARTIAL");
		parsed.put("coverage", Map.of("state", "PARTIAL", "processedUnits", List.of("page:1", "page:2"), "missingUnits", missing,
			"reasons", reasonList));
		parsed.put("blocks", List.of(text, ocr));
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", job);
		envelope.put("file", Map.of("sha256", FILE, "detectedFormat", "PDF"));
		envelope.put("parsedDocument", parsed);
		byte[] raw = jsonMapper.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		return new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARTIAL, "PARTIAL", "a".repeat(64), "pipe-1", "b".repeat(64));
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

	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26OC" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', 'OCR 확인 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, Timestamp.from(T));
		return id;
	}
}
