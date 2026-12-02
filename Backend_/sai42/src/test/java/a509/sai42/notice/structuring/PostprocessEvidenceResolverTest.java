package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.support.IntegrationTest;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 ③-3 앞부분: AI 근거 → BE2 009. 실제 파싱 저장(트리거가 009를 만듦) 위에서 02-final 예시의 근거를 찾는다.
 * 블록 1은 인용 그대로, 블록 2는 원문을 다르게, 블록 3은 공백(009 없음)으로 둔다.
 */
@IntegrationTest
class PostprocessEvidenceResolverTest {

	private static final Instant T = Instant.parse("2026-11-09T01:00:00Z");
	private static final String FILE = "c7e6eff2e027a886912e2f5e4a1b601100de58bce4ab63ff304aafb399aba2af";
	private static final String B1 = "SYNA-p1-b1@89e5bf7395ea";
	private static final String B2 = "SYNA-p1-b2@89e5bf7395ea";
	private static final String B3 = "SYNA-p1-b3@89e5bf7395ea";
	private static final String OTHER_DOC = "SYNB-section0-P0001@853a996d1e78";

	@Autowired
	PostprocessEvidenceResolver resolver;

	@Autowired
	NoticeParseResultStore parseStore;

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper json;

	UUID revision;
	UUID document;
	String prs;

	@BeforeEach
	void setUp() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26EV" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		revision = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status)
			VALUES (?, ?, 1, '000', '합성 데이터 플랫폼 구축', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", revision, opportunity, "in-" + revision, "cn-" + revision);
		UUID object = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class,
			                           storage_uri, mime_type)
			VALUES (?, ?, 'SHA-256', 2494, 'STORED', 'notice-attachment-v1', ?, 'application/pdf')
			""", object, FILE, "notice-attachments/2026/11/" + UUID.randomUUID() + ".pdf");
		document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, stored_object_id,
			                      content_hash)
			VALUES (?, ?, 'ntceSpecDocUrl1', 'SPECIFICATION_ATTACHMENT', '제안요청서.pdf', 'https://www.g2b.go.kr/f',
			        '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE', ?, ?)
			""", document, revision, object, FILE);
		UUID run = recorder.start(revision, document, 1, FILE, "test-policy", T).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, T, T.plus(Duration.ofMinutes(1)))).isTrue();
		prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
		parseStore.accept(run, parsed(prs, job), null);
	}

	@Test
	void 인용이_같은_근거만_009로_연결하고_나머지는_사유를_돌려준다() {
		PostprocessRequest request = request();
		JsonNode response = json.valueToTree(response());

		var resolved = resolver.resolveKeys(request, response, List.of(B1, B2, B3, OTHER_DOC, "NOPE"));

		assertThat(resolved.spans()).containsOnlyKeys(B1);
		assertThat(resolved.spans().get(B1)).isEqualTo(span("SYNA-p1-b1"));
		assertThat(resolved.failures()).containsExactlyInAnyOrderEntriesOf(Map.of(
			B2, "QUOTE_MISMATCH",
			B3, "SPAN_NOT_FOUND",
			OTHER_DOC, "EVIDENCE_SOURCE_MISMATCH",
			"NOPE", "EVIDENCE_KEY_UNKNOWN"));
	}

	@Test
	void 응답이_참조한_근거_키는_모두_evidence_맵에_있다() {
		JsonNode response = json.valueToTree(response());

		var keys = PostprocessEvidenceResolver.referencedKeys(response);

		assertThat(keys).isNotEmpty().contains(B1);
		keys.forEach(k -> assertThat(response.path("evidence").path(k).isObject()).as(k).isTrue());
	}

	@Test
	void 제출_목록_블록은_요청_입력의_P로_찾는다() {
		PostprocessRequest request = request();

		var resolved = resolver.resolveBlocks(request, document.toString(), List.of("SYNA-p1-b1", "SYNA-p9-b9"));
		var unknown = resolver.resolveBlocks(request, UUID.randomUUID().toString(), List.of("SYNA-p1-b1"));

		assertThat(resolved.spans()).containsExactlyEntriesOf(Map.of(document + "/SYNA-p1-b1", span("SYNA-p1-b1")));
		assertThat(resolved.failures()).containsExactlyEntriesOf(Map.of(document + "/SYNA-p9-b9", "SPAN_NOT_FOUND"));
		assertThat(unknown.spans()).isEmpty();
		assertThat(unknown.failures().values()).containsExactly("EVIDENCE_SOURCE_MISMATCH");
	}

	private UUID span(String blockId) {
		return jdbc.queryForObject("SELECT id FROM evidence_span WHERE span_key = ?", UUID.class, prs + ":" + blockId);
	}

	// ---- 02-final 예시를 이 공고·문서·P로 바꾼다(SYNB는 요청 입력에서 뺌) ----

	private PostprocessRequest request() {
		Map<String, Object> r = json.readValue(rewrite(resource("02-final.request.json")), MAP);
		((List<?>) r.get("requestedInputs")).removeIf(i -> !String.valueOf(((Map<?, ?>) i).get("inputKey")).equals("PARSE:" + prs));
		return json.convertValue(r, PostprocessRequest.class);
	}

	private Map<String, Object> response() {
		return json.readValue(rewrite(resource("02-final.response.json")), MAP);
	}

	private String rewrite(String text) {
		return text.replace("prs-SYNA-1", prs).replace("\"SYNA\"", "\"" + document + "\"")
			.replace("\"nv-synthetic\"", "\"" + revision + "\"");
	}

	private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
	};

	private VerifiedResult parsed(String prs, String job) {
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseResultId", prs);
		parsed.put("fileSha256", FILE);
		parsed.put("documentStatus", "PARSED");
		parsed.put("coverage", Map.of("state", "COMPLETE", "missingUnits", List.of(), "reasons", List.of()));
		parsed.put("blocks", List.of(block(1, "1. 사업개요"), block(2, "가. 사업명: 다른 이름"), block(3, "   ")));
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", job);
		envelope.put("file", Map.of("sha256", FILE, "detectedFormat", "PDF"));
		envelope.put("parsedDocument", parsed);
		byte[] raw = json.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		return new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARSED, "COMPLETE", "a".repeat(64), "pipe-1",
			"b".repeat(64));
	}

	private static Map<String, Object> block(int n, String text) {
		Map<String, Object> block = new LinkedHashMap<>();
		block.put("blockId", "SYNA-p1-b" + n);
		block.put("order", n);
		block.put("kind", "TEXT");
		block.put("location", Map.of("page", 1, "block", n));
		block.put("text", text);
		return block;
	}

	private static String resource(String name) {
		try (InputStream in = PostprocessEvidenceResolverTest.class.getResourceAsStream("/contract/postprocess-v1/" + name)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (java.io.IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
