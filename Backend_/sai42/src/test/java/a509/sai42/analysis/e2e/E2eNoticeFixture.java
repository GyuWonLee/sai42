package a509.sai42.analysis.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.quality.NoticeQualityPolicy;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.structuring.NoticeAdoptionService;
import a509.sai42.notice.structuring.NoticeResultSetStore;
import a509.sai42.notice.structuring.NoticeResultSetStore.InputRef;
import a509.sai42.notice.structuring.PostprocessRequest;
import a509.sai42.notice.structuring.PostprocessResponseIdentity;
import a509.sai42.notice.structuring.PostprocessResponseValidator;
import a509.sai42.notice.structuring.PostprocessResultStore;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 종단 시험의 BE2 공고 자료. BE2의 실제 쓰기 경로만 쓴다(봉인된 BE2 행을 직접 고치지 않는다):
 * 첨부 바이트 저장(파일 저장소) → 006·007 → 파싱 저장(009) → postprocess/v3 FINAL R 저장·근거 연결·봉인(v3) → S1~S4 → 채택.
 * <ul>
 *   <li>R은 AI v5.1 합성 FINAL 사례({@code contracts/be3-e2e/<사례>/}, BE3-v51-fixtures 원본 그대로)다. BE2 v3 채택 표본
 *       ({@code contracts/be3-e2e/be2-v3-performance-sample.json}, BE2 PostprocessV3SampleStoreTest 산출)과 같은 사례
 *       ({@code performance-joint-conditional}: PERFORMANCE GTE 5억 KRW·3년·공동실적 CONDITIONAL)를 같은 BE2 쓰기 경로로 저장한다.
 *       참가 제한 시나리오는 같은 v5.1 묶음의 {@code size-small}(COMPANY_SIZE 소기업, 기준 NOT_SPECIFIED)을 쓴다 — BE2 v3 규모 표본
 *       ({@code contracts/be3-e2e/be2-v3-company-size-sample.json})과 같은 조건이다.</li>
 *   <li>문서·파싱·버전 ID와 문서 지문만 이 공고 값으로 바꾸고, 결과 ID·내용 지문은 AI처럼 다시 계산한다(BE2 검증기 계산).</li>
 *   <li>문서 지문은 실제 저장 바이트의 SHA-256이며 S1 지문·006·007 해시와 같다(BE2 고정 문서 포트 조건).</li>
 *   <li>핵심 과업은 2개(D-4 대표 + D-6 병합, T-5)다. BE2 표본은 3개(T-5·D-6 각각 채택)지만 두 과업의 근거가 같아 1단계 추출 후보를
 *       BE2 대응기가 한 과업으로 정할 수 없으므로(전부 대응이 아니면 승인 대기) 병합으로 둔다.</li>
 *   <li>품질은 승인(READY), 정형 제한(면허·지역)은 빈 값(EMPTY). 날짜는 표본처럼 게시일·입찰 마감만 있고(등록 마감 없음) 마감은 미래다.</li>
 * </ul>
 */
final class E2eNoticeFixture {

	/** 시험 공고 하나: 분석 대상 신청 단위({@code opportunity}·{@code unitRevision})와 채택을 가진 부모 공고 버전({@code revision}). */
	record Notice(String caseName, UUID opportunity, UUID unitRevision, UUID revision, UUID documentA, UUID documentB, UUID bundle,
				  Map<String, UUID> requirements, Map<String, UUID> rules, Map<String, UUID> criteria) {
	}

	private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
	};
	/** v5.1 사례(SYNA·SYNB 요청 입력)가 쓰는 두 문서 지문(원문). 실제 저장 바이트의 지문으로 바꾼다. */
	private static final String SAMPLE_FILE_A = "c7e6eff2e027a886912e2f5e4a1b601100de58bce4ab63ff304aafb399aba2af";
	private static final String SAMPLE_FILE_B = "6b29238219575a2c8f9f5b706cae056d49b73d977926bd69d852b3f9a5d854da";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final JsonMapper json;
	private final FileStorage storage;
	private final QualityTransitionService transitions;
	private final DocumentProcessingRunRecorder recorder;
	private final NoticeParseResultStore parseStore;
	private final NoticeResultSetStore setStore;
	private final PostprocessResponseValidator validator;
	private final PostprocessResultStore resultStore;
	private final NoticeAdoptionService adoption;

	E2eNoticeFixture(JdbcTemplate jdbc, TransactionTemplate tx, JsonMapper json, FileStorage storage, QualityTransitionService transitions,
		DocumentProcessingRunRecorder recorder, NoticeParseResultStore parseStore, NoticeResultSetStore setStore,
		PostprocessResponseValidator validator, PostprocessResultStore resultStore, NoticeAdoptionService adoption) {
		this.jdbc = jdbc;
		this.tx = tx;
		this.json = json;
		this.storage = storage;
		this.transitions = transitions;
		this.recorder = recorder;
		this.parseStore = parseStore;
		this.setStore = setStore;
		this.validator = validator;
		this.resultStore = resultStore;
		this.adoption = adoption;
	}

	/**
	 * @param title         공고 제목
	 * @param classification 공고 분류 코드(8.1 관심 분야 필터, 시험 코드 TEST_AI 등)
	 * @param caseName      v5.1 FINAL 사례 이름({@code contracts/be3-e2e/} 아래 폴더)
	 */
	Notice create(String title, String classification, String caseName) {
		Instant t = Instant.now().minus(Duration.ofHours(1));
		String noticeNo = "R26E2E" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		UUID revision = revision(title, t, null, noticeNo)[1];
		// 분석 대상은 신청 단위(채택·문서·마감은 부모 공고 버전에 있다)
		var unitIds = revision(title, t, revision, noticeNo);
		byte[] bytesA = pdf("제안요청서 " + revision), bytesB = pdf("과업지시서 " + revision);
		String fileA = RequestHasher.sha256(bytesA), fileB = RequestHasher.sha256(bytesB);
		UUID documentA = document(revision, "ntceSpecDocUrl1", "제안요청서.pdf", bytesA, fileA);
		UUID documentB = document(revision, "ntceSpecDocUrl2", "과업지시서.pdf", bytesB, fileB);
		String responseText = caseResource(caseName, "final-response.json");
		String prsA = parse(revision, documentA, fileA, "SYNA", t, responseText);
		String prsB = parse(revision, documentB, fileB, "SYNB", t, responseText);
		Rewrite rewrite = new Rewrite(revision, documentA, documentB, prsA, prsB, fileA, fileB);

		// R: 실제 BE2 검증·저장·근거 연결·봉인
		PostprocessRequest request = json.convertValue(json.readValue(rewrite.apply(caseResource(caseName, "postprocess-request.json")), MAP), PostprocessRequest.class);
		Map<String, Object> response = json.readValue(rewrite.apply(responseText), MAP);
		PostprocessResponseIdentity.reseal(response);
		var validated = validator.validate(request, json.valueToTree(response));
		UUID attempt = setStore.startAttempt(revision, "structuring/v1",
			List.of(new InputRef("PARSE:" + prsA, fileA), new InputRef("PARSE:" + prsB, fileB)), t).runId();
		assertThat(setStore.markProcessing(attempt, "aistr-" + UUID.randomUUID(), t.plusSeconds(1))).isTrue();
		var stored = resultStore.store(revision, attempt, request, validated);
		assertThat(stored.evidence().failures()).as("FINAL 근거가 모두 009로 연결").isEmpty();
		UUID set = stored.resultSetId();

		// S1~S4 → 채택 묶음
		List<String> areas = jdbc.queryForList("SELECT area FROM notice_result_set_area WHERE result_set_id = ? ORDER BY area", String.class, set);
		UUID s1 = adoption.inputSelection(revision, "select/v1", 2, List.of(
			new NoticeAdoptionService.InputItem("PARSE:" + prsA, "DOCUMENT", fileA, "REQUIRED", areas, null, null),
			new NoticeAdoptionService.InputItem("PARSE:" + prsB, "DOCUMENT", fileB, "REQUIRED", areas, null, null)));
		UUID s2 = adoption.reviewSnapshot(revision, s1, "agg/v1", true, null, List.of(
				new NoticeAdoptionService.InputAdoption("PARSE:" + prsA, set, areas),
				new NoticeAdoptionService.InputAdoption("PARSE:" + prsB, set, areas)),
			List.of(new NoticeAdoptionService.Proof("REQUIRED_INPUTS_COMPLETE", "PROVEN", Map.of("inputs", 2))), Map.of());
		Map<String, UUID> requirements = ids("SELECT id, item_id FROM requirement WHERE result_set_id = ?", set);
		UUID s3 = adoption.coreTaskSelection(revision, s2, "task/v1", List.of(
			new NoticeAdoptionService.TaskItem(requirements.get("D-4"), set, "ADOPTED", "core-1", null, null, List.of()),
			new NoticeAdoptionService.TaskItem(requirements.get("T-5"), set, "ADOPTED", "core-2", null, null, List.of()),
			new NoticeAdoptionService.TaskItem(requirements.get("D-6"), set, "MERGED", null, "core-1", null, List.of())), 0, null);
		UUID s4 = adoption.equalWeightPackage(revision, s3).orElseThrow();
		UUID bundle = adoption.bundle(revision, s2, s3, s4, "READY");
		adoption.adopt(revision, bundle, "SYSTEM", "e2e", "INITIAL", t.plusSeconds(120));

		// 8.1 관심 분야 필터(공고 분류)와 마감(미래)
		jdbc.update("""
			INSERT INTO opportunity_classifications(id,opportunity_revision_id,scope_status,business_field_codes_json,classification_reason,
			    basis_refs_json,rules_version,canonical_path)
			VALUES(?,?,'IN_SERVICE_SCOPE',jsonb_build_array(jsonb_build_object('code',?::text)),'e2e','[]',
			    'scope-rules/v1+tech-fields/V202611031500_02','/classification')""", UUID.randomUUID(), unitIds[1], classification);
		Instant now = Instant.now();
		deadline(revision, "bidClseDt", "APPLICATION", now.plus(Duration.ofDays(19)));

		return new Notice(caseName, unitIds[0], unitIds[1], revision, documentA, documentB, bundle, requirements,
			ids("SELECT id, item_id FROM eligibility_rule WHERE result_set_id = ?", set),
			ids("SELECT id, item_id FROM evaluation_criterion WHERE result_set_id = ?", set));
	}

	/**
	 * 1단계 추출 응답(GMS 원문 형태). BE3 추출 합성 표본(11-09)을 응답 계약 칸으로 옮기고 문서 ID를 이 공고 문서로 바꾼다.
	 * 평가·과업 후보는 표본 그대로(같은 SYNA·SYNB 블록), 자격 후보는 이 사례의 자격 조건 하나(조건 문장, 근거 블록 원문 인용)로 바꾼다:
	 * BE2 대응기는 후보 전부가 대응해야 승인한다.
	 */
	ObjectNode extractionAnswer(Notice notice) {
		String sample = resource("../be3-extraction-sample/1_ready_with_evidence_extraction.json")
			.replace("01a1beb6-552c-7513-b713-5598714feb53", notice.documentA().toString())
			.replace("01a1beb6-5530-72df-ac40-1c3ade653905", notice.documentB().toString());
		JsonNode tree = json.readTree(sample);
		ObjectNode wire = json.createObjectNode();
		ArrayNode documents = wire.putArray("documentReadStatus");
		tree.path("documents").forEach(d -> documents.addObject().put("documentId", d.path("documentId").asString())
			.put("status", d.path("status").asString()).putNull("reason"));
		ArrayNode eligibility = wire.putArray("eligibilityCandidates");
		ArrayNode official = wire.putArray("officialCriteria");
		wire.putArray("officialBonusCriteria");
		ArrayNode tasks = wire.putArray("taskCandidates");
		JsonNode node = json.readTree(caseResource(notice.caseName(), "final-response.json")).path("eligibilityTree").path("tree").path("nodes").path(0);
		String quote = blockQuote(notice.caseName(), node.path("sourceBlockIds").path(0).asString());
		ObjectNode rule = eligibility.addObject();
		rule.put("candidateId", "elig-1");
		rule.putNull("parentId");
		rule.put("title", node.path("condition").asString());
		rule.put("detail", quote);
		rule.putNull("originalPoints");
		rule.putNull("unit");
		rule.putNull("method");
		rule.putArray("noticeCitations").addObject().put("documentId", notice.documentA().toString()).put("page", 2)
			.put("location", "2. 입찰참가자격 > 나").put("quote", quote);
		for (JsonNode c : tree.path("candidates")) {
			if ("ELIGIBILITY".equals(c.path("kind").asString())) continue;
			ObjectNode candidate = json.createObjectNode();
			candidate.put("candidateId", c.path("candidateId").asString());
			candidate.set("parentId", c.path("parentId"));
			candidate.put("title", c.path("title").asString());
			// 응답 계약은 설명이 필수다(표본은 자격·평가 후보의 설명이 비어 있어 제목을 쓴다)
			candidate.put("detail", c.path("detail").isString() ? c.path("detail").asString() : c.path("title").asString());
			candidate.set("originalPoints", c.path("maxScore"));
			candidate.set("unit", c.path("unit"));
			candidate.set("method", c.path("method"));
			candidate.set("noticeCitations", c.path("citations").deepCopy());
			switch (c.path("kind").asString()) {
				case "TASK" -> tasks.add(candidate);
				case "OFFICIAL_QUANTITATIVE" -> official.add(candidate.put("evaluationType", "QUANTITATIVE"));
				// 공식 채점 정책은 정량 항목만 모델에 보낸다(정성은 최저점이 없어 평가 불가). 채점 호출이 한 번 나가도록
				// 기술 평가 잎 하나(수행 방법론)를 정량으로 추출한 것으로 둔다. 사업 이해도(정성)는 평가 불가로 빠진다
				default -> official.add(candidate.put("evaluationType",
					"eval-2".equals(c.path("candidateId").asString()) ? "QUANTITATIVE" : "QUALITATIVE"));
			}
		}
		wire.set("extractionCoverage", tree.path("extractionCoverage").deepCopy());
		wire.putArray("unresolvedItems");
		return wire;
	}

	// ---- BE2 쓰기 경로 도우미(PostprocessResultStoreTest·NoticeFixedDocumentPortAdapterTest와 같은 순서) ----

	/**
	 * 공고(또는 신청 단위)·확정 버전(품질 승인, 정형 제한 빈 값) + seq=1 초기 품질 전이. 분석 대기열은 신청 단위만 받는다(항목 가드).
	 * @param parent 신청 단위면 부모 공고 버전, 공고면 null
	 * @return {공고 ID, 버전 ID}
	 */
	private UUID[] revision(String title, Instant t, UUID parent, String noticeNo) {
		UUID opportunity = IdGenerator.newId();
		String key = noticeNo + (parent == null ? "" : "-1");
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', ?, ?, ?)
			""", opportunity, noticeNo, Timestamp.from(t), Timestamp.from(t), parent == null ? "ANNOUNCEMENT" : "APPLICATION_UNIT", key,
			parent == null ? "" : "1");
		QualityState quality = NoticeQualityPolicy.withStages("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "APPROVED");
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at, notice_published_at, parent_opportunity_revision_id)
			VALUES (?, ?, 1, '000', ?, 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"EMPTY","content_sha256":null},"basis_amount":{"status":"EMPTY","content_sha256":null},"license_limit":{"status":"EMPTY","content_sha256":null},"participation_region":{"status":"EMPTY","content_sha256":null}}}'::jsonb,
			        CAST(? AS jsonb), ?, 1, 'COMPLETE', 'FINALIZED', ?, ?, ?)
			""", id, opportunity, title, "in-" + id, "cn-" + id, json.writeValueAsString(quality.stateJson()), quality.overallStatus(),
			Timestamp.from(t), parent == null ? Timestamp.from(t.minus(Duration.ofDays(1))) : null, parent);
		tx.executeWithoutResult(status -> transitions.recordInitial(id, quality,
			new QualityTransitionService.Actor(QualityTransitionService.Actor.Type.SYSTEM, "e2e"),
			new QualityTransitionService.Reason("E2E", "종단 시험 초기 승인"), NoticeQualityPolicy.VERSION, t));
		return new UUID[] {opportunity, id};
	}

	private static byte[] pdf(String label) {
		return ("%PDF-1.4\n% 종단 시험 합성 첨부: " + label + "\n%%EOF\n").getBytes(StandardCharsets.UTF_8);
	}

	/** 첨부 바이트를 공고 첨부 영역에 실제로 저장하고 007·006을 그 지문으로 만든다. */
	private UUID document(UUID revision, String sourceKey, String name, byte[] bytes, String sha) {
		String key = FileStorage.newKey(StorageArea.NOTICE_ATTACHMENTS, "pdf");
		storage.store(StorageArea.NOTICE_ATTACHMENTS, key, new ByteArrayInputStream(bytes), "application/pdf");
		UUID object = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class,
			                           storage_uri, mime_type)
			VALUES (?, ?, 'SHA-256', ?, 'STORED', 'notice-attachment-v1', ?, 'application/pdf')
			""", object, sha, bytes.length, "notice-attachments/" + key);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, stored_object_id,
			                      content_hash)
			VALUES (?, ?, ?, 'SPECIFICATION_ATTACHMENT', ?, 'https://www.g2b.go.kr/f',
			        '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE', ?, ?)
			""", id, revision, sourceKey, name, object, sha);
		return id;
	}

	/** FINAL이 가리키는 그 문서의 블록(근거 인용 = 블록 원문)으로 파싱 저장한다. */
	private String parse(UUID revision, UUID document, String file, String label, Instant t, String responseText) {
		UUID run = recorder.start(revision, document, 1, file, "test-policy", t).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, t, t.plus(Duration.ofMinutes(1)))).isTrue();
		String prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseResultId", prs);
		parsed.put("fileSha256", file);
		parsed.put("documentStatus", "PARSED");
		parsed.put("coverage", Map.of("state", "COMPLETE", "missingUnits", List.of(), "reasons", List.of()));
		parsed.put("blocks", blocks(label, responseText));
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", job);
		envelope.put("file", Map.of("sha256", file, "detectedFormat", "PDF"));
		envelope.put("parsedDocument", parsed);
		byte[] raw = json.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		parseStore.accept(run, new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARSED, "COMPLETE", "a".repeat(64),
			"pipe-1", "b".repeat(64)), null);
		return prs;
	}

	/** FINAL이 가리키는 그 문서의 블록. v3 근거는 원문을 {@code displayQuote}에 싣는다(v1은 {@code quote}). */
	private List<Map<String, Object>> blocks(String label, String responseText) {
		JsonNode response = json.readTree(responseText);
		Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
		response.path("evidence").forEach(e -> {
			if (label.equals(e.path("documentId").asString())) {
				Map<String, Object> block = new LinkedHashMap<>();
				block.put("blockId", e.path("blockId").asString());
				block.put("kind", "TEXT");
				block.put("location", json.convertValue(e.path("location"), MAP));
				block.put("text", e.path("quote").isString() ? e.path("quote").asString() : e.path("displayQuote").asString());
				byId.putIfAbsent(e.path("blockId").asString(), block);
			}
		});
		response.path("submissionDocuments").path("lists").forEach(l -> {
			if (label.equals(l.path("documentId").asString())) {
				l.path("items").forEach(i -> i.path("blockIds").forEach(b -> byId.computeIfAbsent(b.asString(), id -> {
					Map<String, Object> block = new LinkedHashMap<>();
					block.put("blockId", id);
					block.put("kind", "TEXT");
					block.put("location", Map.of("block", id));
					block.put("text", id);
					return block;
				})));
			}
		});
		List<Map<String, Object>> blocks = new ArrayList<>(byId.values());
		for (int i = 0; i < blocks.size(); i++) blocks.get(i).put("order", i + 1);
		return blocks;
	}

	/** 예시 원문의 문서·파싱·버전 ID와 문서 지문을 이 공고 값으로 바꾼다. */
	private record Rewrite(UUID revision, UUID documentA, UUID documentB, String prsA, String prsB, String fileA, String fileB) {
		String apply(String text) {
			return text.replace("prs-SYNA-1", prsA).replace("prs-SYNB-1", prsB)
				.replace("\"SYNA\"", "\"" + documentA + "\"").replace("\"SYNB\"", "\"" + documentB + "\"")
				.replace("\"nv-synthetic\"", "\"" + revision + "\"")
				.replace(SAMPLE_FILE_A, fileA).replace(SAMPLE_FILE_B, fileB);
		}
	}

	private void deadline(UUID revision, String key, String type, Instant endsAt) {
		jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    ends_at, timezone_name, schedule_raw, interpretation_status)
			VALUES (?, ?, ?, ?, ?, ?, 'Asia/Seoul', ?, 'SUCCEEDED')
			""", IdGenerator.newId(), revision, "schedule/" + key, key, type, Timestamp.from(endsAt), endsAt.toString());
	}

	private Map<String, UUID> ids(String sql, UUID set) {
		Map<String, UUID> ids = new LinkedHashMap<>();
		jdbc.queryForList(sql, set).forEach(r -> ids.put((String) r.get("item_id"), (UUID) r.get("id")));
		return ids;
	}

	/** 사례 FINAL의 블록 원문(근거 표시 인용). */
	private String blockQuote(String caseName, String blockId) {
		for (JsonNode e : json.readTree(caseResource(caseName, "final-response.json")).path("evidence")) {
			if (blockId.equals(e.path("blockId").asString())) return e.path("displayQuote").asString();
		}
		throw new IllegalStateException("No evidence block " + blockId);
	}

	private static String caseResource(String caseName, String name) {
		return read("/contracts/be3-e2e/" + caseName + "/" + name);
	}

	private static String resource(String name) {
		return read("/contract/postprocess-v1/" + name);
	}

	private static String read(String path) {
		try (InputStream in = E2eNoticeFixture.class.getResourceAsStream(path)) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (java.io.IOException e) {
			throw new IllegalStateException(e);
		}
	}
}
