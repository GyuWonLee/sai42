package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.structuring.NoticeAdoptionService.InputItem;
import a509.sai42.notice.structuring.PostprocessRequest.Extraction;
import a509.sai42.notice.structuring.PostprocessRequestBuilder.NotBuildable;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 ① 요청 만들기(AI 11-09 postprocess/v1 계약). 실제 P 저장 경로로 만든 파싱 결과와 S1에서 요청을 만들고,
 * 계약 원본 요청 스키마(test resources contract/postprocess-v1)의 필수 칸·칸 이름·enum·pattern으로 검사한다.
 */
@IntegrationTest
class PostprocessRequestBuilderTest {

	private static final Instant T = Instant.parse("2026-11-09T01:00:00Z");
	private static final String FILE = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";
	private static final String BLOCKS = "b".repeat(64);
	private static final String BODY_FP = "c".repeat(64);
	private static final Extraction EXTRACTION = new Extraction("v4.2", "notice-structure-0.1", "seg-v2",
		"v4.2-s1-b8f2f9bc2ff7", "v4.2-s2-337526b1707d");

	@Autowired
	PostprocessRequestBuilder builder;

	@Autowired
	NoticeParseResultStore parseStore;

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	NoticeAdoptionService adoption;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	UUID revision;
	UUID document;
	String prs;

	@BeforeEach
	void setUp() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26PP" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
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
			VALUES (?, ?, 2, '001', '데이터 플랫폼 구축 용역', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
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
		// 채택(S1)은 확정 버전에만: 파싱 저장 뒤 확정으로 둔다
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ? WHERE id = ?",
			Timestamp.from(T.plusSeconds(60)), revision);
	}

	@Test
	void S1과_현재_P로_계약_스키마에_맞는_준비_요청을_만들고_원_블록을_빈_블록까지_그대로_보낸다() throws Exception {
		UUID s1 = adoption.inputSelection(revision, "select/v1", 1, List.of(
			new InputItem("PARSE:" + prs, "DOCUMENT", FILE, "REQUIRED",
				List.of("TASK", "ELIGIBILITY", "EVALUATION", "BID_SUBMISSION"), null, null),
			new InputItem("BODY", "BODY", BODY_FP, "OPTIONAL", List.of("TASK"), null, null)));

		String attempt = "00000000-0000-4000-8000-010123456789";
		PostprocessRequest request = builder.build(revision, s1, attempt, EXTRACTION);

		assertThat(request.requestId()).isEqualTo(attempt).isEqualTo(request.structuringAttemptId());
		assertThat(UUID.fromString(request.requestId()).toString()).isEqualTo(attempt);
		assertThat(request.postprocessSchemaMajor()).isEqualTo(PostprocessRequest.SCHEMA_MAJOR).isEqualTo(2);
		assertThat(request.noticeVersionId()).isEqualTo(revision.toString());
		assertThat(request.sourceManifest().title()).isEqualTo("데이터 플랫폼 구축 용역");
		var doc = request.sourceManifest().documents().getFirst();
		assertThat(doc.documentId()).isEqualTo(document.toString());
		assertThat(doc.contentVersion()).isEqualTo(2);
		assertThat(doc.parseResultId()).isEqualTo(prs);
		assertThat(doc.fileSha256()).isEqualTo(FILE);
		assertThat(doc.blocksSha256()).isEqualTo(BLOCKS);
		assertThat(doc.blockCount()).isEqualTo(3);
		assertThat(doc.documentStatus()).isEqualTo("PARSED");
		// 빈 블록("   ")까지 원래 순서대로
		assertThat(request.blocks()).extracting(PostprocessRequest.SourceBlock::text)
			.containsExactly("입찰 참가자격", "   ", "용역 기간: 6개월");
		assertThat(request.blocks().getFirst().textSha256()).isEqualTo(PostprocessRequestBuilder.sha256("입찰 참가자격"));
		assertThat(request.blocks().getFirst().location().path("page").asInt()).isEqualTo(1);
		// location은 P 본문 노드 그대로(키·값·형식 보존, AI 11-09)
		JsonNode bodyBlocks = jsonMapper.readTree(jdbc.queryForObject("""
			SELECT b.body_text FROM notice_document_parse_body b JOIN notice_document_parse_result p ON p.id = b.parse_result_id
			WHERE p.parse_result_id = ?
			""", String.class, prs)).path("parsedDocument").path("blocks");
		for (int i = 0; i < bodyBlocks.size(); i++) {
			assertThat(request.blocks().get(i).location()).isEqualTo(bodyBlocks.get(i).get("location"));
			assertThat(request.blocks().get(i).text()).isEqualTo(bodyBlocks.get(i).get("text").asString());
		}
		assertThat(request.blocks().getFirst().spanKey()).isNull();

		var docInput = request.requestedInputs().stream().filter(i -> i.inputKind().equals("DOCUMENT")).findFirst().orElseThrow();
		assertThat(docInput.parseResultId()).isEqualTo(prs);
		assertThat(docInput.contentFingerprint()).isEqualTo(FILE);
		assertThat(docInput.requiredAreas()).containsExactly("E", "T", "V", "S", "D");
		var body = request.requestedInputs().stream().filter(i -> i.inputKind().equals("BODY")).findFirst().orElseThrow();
		assertThat(body.documentId()).isNull();
		assertThat(body.parseResultId()).isNull();
		assertThat(body.contentFingerprint()).isEqualTo(BODY_FP);
		assertThat(body.requiredAreas()).isEmpty();

		// 계약 원본 요청 스키마 검사(v2, AI 11-10)
		JsonNode json = jsonMapper.readTree(jsonMapper.writeValueAsString(request));
		JsonNode schema;
		try (InputStream in = getClass().getResourceAsStream("/contracts/ai-structuring-v2/schemas/postprocess-v2-request.schema.json")) {
			schema = jsonMapper.readTree(new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}
		List<String> errors = new ArrayList<>();
		check(schema, schema, json, "$", errors);
		assertThat(errors).isEmpty();
	}

	@Test
	void 문서가_없거나_지문이_다르거나_다른_공고의_P면_만들지_않는다() {
		UUID bodyOnly = adoption.inputSelection(revision, "select/v1", 0,
			List.of(new InputItem("BODY", "BODY", BODY_FP, "REQUIRED", List.of("TASK"), null, null)));
		assertThatThrownBy(() -> builder.build(revision, bodyOnly, "a", EXTRACTION))
			.isInstanceOf(NotBuildable.class).extracting(e -> ((NotBuildable) e).code()).isEqualTo("NO_DOCUMENT_INPUT");

		UUID wrongFp = adoption.inputSelection(revision, "select/v1", 1,
			List.of(new InputItem("PARSE:" + prs, "DOCUMENT", BLOCKS, "REQUIRED", List.of("TASK"), null, null)));
		assertThatThrownBy(() -> builder.build(revision, wrongFp, "a", EXTRACTION))
			.isInstanceOf(NotBuildable.class).extracting(e -> ((NotBuildable) e).code()).isEqualTo("FINGERPRINT_MISMATCH");

		UUID unknown = adoption.inputSelection(revision, "select/v1", 1,
			List.of(new InputItem("PARSE:prs-" + "0".repeat(32), "DOCUMENT", FILE, "REQUIRED", List.of("TASK"), null, null)));
		assertThatThrownBy(() -> builder.build(revision, unknown, "a", EXTRACTION))
			.isInstanceOf(NotBuildable.class).extracting(e -> ((NotBuildable) e).code()).isEqualTo("PARSE_RESULT_NOT_FOUND");

		UUID badArea = adoption.inputSelection(revision, "select/v1", 1,
			List.of(new InputItem("PARSE:" + prs, "DOCUMENT", FILE, "REQUIRED", List.of("SOMETHING"), null, null)));
		assertThatThrownBy(() -> builder.build(revision, badArea, "a", EXTRACTION))
			.isInstanceOf(NotBuildable.class).extracting(e -> ((NotBuildable) e).code()).isEqualTo("UNKNOWN_AREA");
	}

	// ---- 도우미 ----

	private VerifiedResult parsed(String prs, String job) {
		List<Map<String, Object>> blocks = List.of(block("b-0001", "TEXT", "입찰 참가자격", 1), block("b-0002", "TEXT", "   ", 2),
			block("b-0003", "TABLE_CELL", "용역 기간: 6개월", 3));
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseResultId", prs);
		parsed.put("fileSha256", FILE);
		parsed.put("documentStatus", "PARSED");
		parsed.put("coverage", Map.of("state", "COMPLETE", "missingUnits", List.of(), "reasons", List.of()));
		parsed.put("blocks", blocks);
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", job);
		envelope.put("file", Map.of("sha256", FILE, "detectedFormat", "PDF"));
		envelope.put("parsedDocument", parsed);
		byte[] raw = jsonMapper.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		return new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARSED, "COMPLETE", "a".repeat(64), "pipe-1",
			BLOCKS);
	}

	private static Map<String, Object> block(String id, String kind, String text, int order) {
		Map<String, Object> block = new LinkedHashMap<>();
		block.put("blockId", id);
		block.put("order", order);
		block.put("kind", kind);
		block.put("locationKind", "PDF_BLOCK");
		block.put("location", Map.of("page", 1, "block", order));
		block.put("text", text);
		return block;
	}

	/** 계약 스키마의 required·additionalProperties false·enum·const·pattern·minItems만 보는 작은 검사기. */
	private static void check(JsonNode root, JsonNode schema, JsonNode value, String path, List<String> errors) {
		if (schema.has("$ref")) {
			String ref = schema.get("$ref").asString().replace("#/$defs/", "");
			check(root, root.get("$defs").get(ref), value, path, errors);
			return;
		}
		if (schema.has("anyOf")) {
			for (JsonNode option : schema.get("anyOf")) {
				List<String> sub = new ArrayList<>();
				check(root, option, value, path, sub);
				if (sub.isEmpty()) {
					return;
				}
			}
			errors.add(path + ": anyOf 불일치");
			return;
		}
		String type = schema.path("type").isString() ? schema.get("type").asString() : null;
		if ("null".equals(type)) {
			if (!value.isNull()) {
				errors.add(path + ": null 아님");
			}
			return;
		}
		if (value.isNull() && type != null) {
			errors.add(path + ": null");
			return;
		}
		if (schema.has("const") && !schema.get("const").equals(value)) {
			errors.add(path + ": const");
		}
		if (schema.has("enum")) {
			boolean found = false;
			for (JsonNode e : schema.get("enum")) {
				found |= e.equals(value);
			}
			if (!found) {
				errors.add(path + ": enum " + value);
			}
		}
		if (schema.has("pattern") && value.isString()
			&& !Pattern.compile(schema.get("pattern").asString()).matcher(value.asString()).find()) {
			errors.add(path + ": pattern " + value.asString());
		}
		if ("object".equals(type) || schema.has("properties")) {
			if (!value.isObject()) {
				errors.add(path + ": 객체 아님");
				return;
			}
			for (JsonNode req : schema.path("required")) {
				if (!value.has(req.asString())) {
					errors.add(path + ": 필수 칸 없음 " + req.asString());
				}
			}
			JsonNode props = schema.path("properties");
			Iterator<String> names = value.propertyNames().iterator();
			while (names.hasNext()) {
				String name = names.next();
				if (props.has(name)) {
					check(root, props.get(name), value.get(name), path + "." + name, errors);
				} else if (schema.path("additionalProperties").isBoolean() && !schema.get("additionalProperties").asBoolean()) {
					errors.add(path + ": 모르는 칸 " + name);
				}
			}
		}
		if ("array".equals(type)) {
			if (!value.isArray()) {
				errors.add(path + ": 배열 아님");
				return;
			}
			if (schema.has("minItems") && value.size() < schema.get("minItems").asInt()) {
				errors.add(path + ": minItems");
			}
			if (schema.has("items")) {
				for (int i = 0; i < value.size(); i++) {
					check(root, schema.get("items"), value.get(i), path + "[" + i + "]", errors);
				}
			}
		}
	}
}
