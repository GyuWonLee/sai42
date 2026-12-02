package a509.sai42.notice.parse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 파싱 결과(P) 저장을 실제 마이그레이션(002·003·006·007·009·015 + V202611052030_02)으로 확인한다.
 * DB-03 1부 4판 2.4 복구 fixture 3가지, 2.9 벡터의 SQL 쪽, 보호 트리거, 앱 역할 유효 권한 검사(BE3 11-05 요청).
 */
@IntegrationTest
class NoticeParseResultStoreTest {

	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");
	private static final String FILE = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";
	private static final String HEX_A = "a".repeat(64);
	private static final String HEX_B = "b".repeat(64);

	@Autowired
	NoticeParseResultStore store;

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JsonMapper jsonMapper;

	UUID revision;
	UUID document;

	@BeforeEach
	void setUp() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26PS" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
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
			VALUES (?, ?, 1, '000', '파싱 저장 테스트', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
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
			VALUES (?, ?, 'ntceSpecDocUrl1', 'SPECIFICATION_ATTACHMENT', '공고문.pdf', 'https://www.g2b.go.kr/f',
			        '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE', ?, ?)
			""", document, revision, object, FILE);
	}

	@Test
	void 블록을_009와_연결표로_저장하고_DB가_공동_벡터와_같은_저장_해시를_재계산한다() {
		UUID run = run("apj-v1", T);
		String prs = prs();

		store.accept(run, result(prs, "apj-v1", HEX_A, "COMPLETE", "PARSED", v1Blocks()), null);

		Map<String, Object> p = jdbc.queryForMap("SELECT * FROM notice_document_parse_result WHERE parse_result_id = ?", prs);
		assertThat(p).containsEntry("block_count", 3).containsEntry("stored_block_count", 2)
			.containsEntry("empty_block_count", 1).containsEntry("stored_blocks_sha256", StoredBlocksHashTest.V1)
			.containsEntry("input_format", "PDF").containsEntry("input_file_sha256", FILE);
		// 2.9 벡터의 SQL 쪽: DB 재계산 = 공동 기준값
		assertThat(jdbc.queryForObject("""
			SELECT encode(sha256(convert_to(coalesce(string_agg(
			           b.block_id || chr(31) || b.block_index::text || chr(31) || b.block_kind || chr(31) || s.content_hash,
			           chr(30) ORDER BY b.block_index), ''), 'UTF8')), 'hex')
			FROM notice_parse_block b JOIN evidence_span s ON s.id = b.evidence_span_id WHERE b.parse_result_id = ?
			""", String.class, p.get("id"))).isEqualTo(StoredBlocksHashTest.V1);
		assertThat(jdbc.queryForList("SELECT content_hash FROM evidence_span WHERE document_id = ? ORDER BY span_key",
			String.class, document)).containsExactly(StoredBlocksHashTest.V1_QUOTE_0, StoredBlocksHashTest.V1_QUOTE_2);
		assertThat(jdbc.queryForObject("SELECT selection_reason FROM notice_document_current_parse WHERE document_id = ?",
			String.class, document)).isEqualTo("FIRST");
		assertThat(extraction()).isEqualTo("SUCCEEDED");
		assertThat(jdbc.queryForObject("SELECT body_text FROM notice_document_parse_body WHERE parse_result_id = ?",
			String.class, p.get("id"))).contains(prs);
	}

	@Test
	void fixture_a_같은_결과_재수신은_쓰기_없이_재사용한다() {
		UUID run = run("apj-a", T);
		String prs = prs();
		VerifiedResult result = result(prs, "apj-a", HEX_A, "COMPLETE", "PARSED", v1Blocks());
		store.accept(run, result, null);
		Map<String, Object> before = counts();

		// P 커밋 뒤 015 종료 전에 중단된 경우: 다음 폴링이 같은 결과를 다시 넘긴다
		store.accept(run, result, null);

		assertThat(counts()).isEqualTo(before);
	}

	@Test
	void fixture_b_같은_parseResultId_다른_지문은_충돌로_거절하고_아무것도_쓰지_않는다() {
		UUID run = run("apj-b", T);
		String prs = prs();
		store.accept(run, result(prs, "apj-b", HEX_A, "COMPLETE", "PARSED", v1Blocks()), null);
		Map<String, Object> before = counts();

		assertThatThrownBy(() -> store.accept(run, result(prs, "apj-b", HEX_B, "COMPLETE", "PARSED", v1Blocks()), null))
			.isInstanceOf(NoticeParseResultStore.ParseResultConflictException.class);
		assertThat(counts()).isEqualTo(before);
	}

	@Test
	void fixture_c_늦게_도착한_과거_세대는_P만_저장하고_포인터와_006은_그대로다() {
		UUID older = run("apj-old", T);
		UUID newer = run("apj-new", T.plusSeconds(60));
		String newPrs = prs();
		store.accept(newer, result(newPrs, "apj-new", HEX_A, "PARTIAL", "PARTIAL", v1Blocks()), null);
		assertThat(extraction()).isEqualTo("PARTIAL");

		String oldPrs = prs();
		store.accept(older, result(oldPrs, "apj-old", HEX_B, "COMPLETE", "PARSED", v1Blocks()), null);

		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_document_parse_result WHERE document_id = ?",
			Integer.class, document)).isEqualTo(2);
		assertThat(jdbc.queryForObject("""
			SELECT p.parse_result_id FROM notice_document_current_parse c
			JOIN notice_document_parse_result p ON p.id = c.parse_result_id WHERE c.document_id = ?
			""", String.class, document)).isEqualTo(newPrs);
		assertThat(extraction()).isEqualTo("PARTIAL");
	}

	@Test
	void 입력_파일_해시가_다르면_거절한다() {
		UUID run = run("apj-x", T);
		VerifiedResult wrong = result(prs(), "apj-x", HEX_A, "COMPLETE", "PARSED", v1Blocks(), HEX_B);
		assertThatThrownBy(() -> store.accept(run, wrong, null))
			.isInstanceOf(NoticeParseResultStore.ParseInputMismatchException.class);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_document_parse_result WHERE document_id = ?",
			Integer.class, document)).isZero();
	}

	@Test
	void P와_블록은_바꾸거나_지울_수_없고_009_파싱_근거는_SOURCE_DELETED_전이만_된다() {
		UUID run = run("apj-g", T);
		String prs = prs();
		store.accept(run, result(prs, "apj-g", HEX_A, "COMPLETE", "PARSED", v1Blocks()), null);
		UUID span = jdbc.queryForObject("SELECT id FROM evidence_span WHERE document_id = ? ORDER BY span_key LIMIT 1",
			UUID.class, document);

		assertThatThrownBy(() -> jdbc.update("UPDATE notice_document_parse_result SET pipeline_version = 'x' WHERE parse_result_id = ?", prs))
			.hasMessageContaining("불변");
		assertThatThrownBy(() -> jdbc.update("DELETE FROM notice_parse_block WHERE document_id = ?", document))
			.hasMessageContaining("불변");
		assertThatThrownBy(() -> jdbc.update("UPDATE evidence_span SET quote_text = '바꿈' WHERE id = ?", span))
			.hasMessageContaining("SOURCE_DELETED");
		assertThatThrownBy(() -> jdbc.queryForObject("SELECT fn_be2_set_evidence_availability(?, 'BLOCKED', '정책')",
			Boolean.class, span)).hasMessageContaining("허용되지 않는");
		assertThat(jdbc.queryForObject("SELECT fn_be2_set_evidence_availability(?, 'SOURCE_DELETED', '원본 파기')",
			Boolean.class, span)).isTrue();
		assertThat(jdbc.queryForObject("SELECT availability_status FROM evidence_span WHERE id = ?", String.class, span))
			.isEqualTo("SOURCE_DELETED");
		// 되돌림 없음
		assertThatThrownBy(() -> jdbc.update("UPDATE evidence_span SET availability_status = 'AVAILABLE' WHERE id = ?", span))
			.hasMessageContaining("SOURCE_DELETED");
	}

	@Test
	void 블록은_P를_만든_트랜잭션에서만_추가할_수_있다() {
		UUID run = run("apj-s", T);
		String prs = prs();
		store.accept(run, result(prs, "apj-s", HEX_A, "COMPLETE", "PARSED", v1Blocks()), null);
		UUID parseId = jdbc.queryForObject("SELECT id FROM notice_document_parse_result WHERE parse_result_id = ?",
			UUID.class, prs);
		UUID span = jdbc.queryForObject("SELECT id FROM evidence_span WHERE document_id = ? LIMIT 1", UUID.class, document);

		assertThatThrownBy(() -> jdbc.update("""
			INSERT INTO notice_parse_block (parse_result_id, document_id, block_index, block_id, block_kind, evidence_span_id)
			VALUES (?, ?, 9, 'late', 'TEXT', ?)
			""", parseId, document, span)).hasMessageContaining("봉인");
	}

	@Test
	void 블록_ID에_구분_문자가_있으면_저장하지_않는다() {
		UUID run = run("apj-d", T);
		List<Map<String, Object>> blocks = new ArrayList<>(v1Blocks());
		blocks.set(0, block("b\u001F1", "TEXT", "입찰 참가자격", 1));
		assertThatThrownBy(() -> store.accept(run, result(prs(), "apj-d", HEX_A, "COMPLETE", "PARSED", blocks), null))
			.hasMessageContaining("notice_parse_block");
	}

	@Test
	void 앱_역할은_권한_정리_뒤_파싱_저장_객체에_직접_쓸_수_없고_함수_실행만_된다() {
		String role = "be2_parse_app_" + UUID.randomUUID().toString().substring(0, 8);
		tx.executeWithoutResult(status -> {
			jdbc.execute("CREATE ROLE " + role + " NOLOGIN");
			// 공통 grants를 다시 실행한 상황
			jdbc.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA " + schema() + " TO " + role);
			jdbc.execute("SELECT fn_be2_restrict_parse_privileges('" + role + "')");
		});
		for (String table : List.of("notice_document_parse_result", "notice_document_parse_body", "notice_parse_block",
			"notice_document_current_parse", "evidence_span")) {
			for (String privilege : List.of("INSERT", "UPDATE", "DELETE")) {
				assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, ?, ?)", Boolean.class, role, table, privilege))
					.as(table + " " + privilege).isFalse();
			}
			assertThat(jdbc.queryForObject("SELECT has_table_privilege(?, ?, 'SELECT')", Boolean.class, role, table))
				.isTrue();
		}
		assertThat(jdbc.queryForObject("SELECT has_column_privilege(?, 'document', 'extraction_status', 'UPDATE')",
			Boolean.class, role)).isFalse();
		assertThat(jdbc.queryForObject("SELECT has_column_privilege(?, 'document', 'download_status', 'UPDATE')",
			Boolean.class, role)).isTrue();
		for (String fn : List.of("fn_be2_store_parse_result(uuid,jsonb,jsonb,text)", "fn_be2_apply_parse_selection(uuid,uuid)",
			"fn_be2_record_parse_outcome(uuid,uuid,text)", "fn_be2_set_evidence_availability(uuid,text,text)")) {
			assertThat(jdbc.queryForObject("SELECT has_function_privilege(?, ?, 'EXECUTE')", Boolean.class, role, fn))
				.as(fn).isTrue();
		}
		assertThat(jdbc.queryForObject("SELECT has_function_privilege(?, 'fn_be2_restrict_parse_privileges(name)', 'EXECUTE')",
			Boolean.class, role)).isFalse();
		tx.executeWithoutResult(status -> {
			jdbc.execute("REVOKE ALL ON ALL TABLES IN SCHEMA " + schema() + " FROM " + role);
			jdbc.execute("REVOKE ALL ON FUNCTION fn_be2_store_parse_result(uuid,jsonb,jsonb,text), "
				+ "fn_be2_apply_parse_selection(uuid,uuid), fn_be2_record_parse_outcome(uuid,uuid,text), "
				+ "fn_be2_set_evidence_availability(uuid,text,text) FROM " + role);
			jdbc.execute("DROP ROLE " + role);
		});
	}

	@Test
	void P_없이_끝난_시도는_현재_P가_없을_때만_006에_남긴다() {
		UUID failed = run("apj-f", T);
		store.recordOutcome(failed, "UNSUPPORTED_FORMAT");
		assertThat(extraction()).isEqualTo("UNSUPPORTED_FORMAT");

		UUID ok = run("apj-ok", T.plusSeconds(1));
		store.accept(ok, result(prs(), "apj-ok", HEX_A, "COMPLETE", "PARSED", v1Blocks()), null);
		assertThat(extraction()).isEqualTo("SUCCEEDED");
		UUID later = run("apj-late", T.plusSeconds(2));
		store.recordOutcome(later, "FAILED");
		assertThat(extraction()).isEqualTo("SUCCEEDED");
	}

	@Test
	void 형식불일치_재접수는_명시승인과_새정책에서만_한번_허용하고_기존P를_보존한다() {
		jdbc.update("UPDATE document SET original_name='입찰공고서' WHERE id=?", document);
		String job = "format-mismatch-" + UUID.randomUUID();
		UUID previous = run(job, T);
		VerifiedResult original = result(prs(), job, HEX_A, "NOT_PROCESSED", "UNSUPPORTED_FORMAT", List.of());
		var body = (tools.jackson.databind.node.ObjectNode) jsonMapper.readTree(original.rawBody());
		((tools.jackson.databind.node.ObjectNode) body.path("parsedDocument").path("coverage"))
			.putArray("reasons").addObject().put("code", "DECLARED_FORMAT_MISMATCH");
		VerifiedResult mismatch = new VerifiedResult(jsonMapper.writeValueAsBytes(body), original.parseResultId(),
			original.resultContentSha256(), original.documentStatus(), original.coverageState(),
			original.parseIdentitySha256(), original.pipelineVersion(), original.blocksSha256());
		store.accept(previous, mismatch, null);
		recorder.finish(previous, DocumentProcessingRunRecorder.Terminal.SUCCEEDED, T.plusSeconds(1), null, null);
		var clock = java.time.Clock.fixed(T.plusSeconds(600), java.time.ZoneOffset.UTC);
		var settings = new NoticeDocumentParseConfiguration.Properties(revision, "new-mime-policy",
			Duration.ofMinutes(5),Duration.ofSeconds(5),Duration.ofMinutes(5),Duration.ofMinutes(3),
			Duration.ofMinutes(30),1,true);
		var runner = org.mockito.Mockito.mock(NoticeDocumentParseRunner.class);
		var selected = new NoticeDocumentParseScheduler(runner,jdbc,clock,settings);
		assertThat(selected.candidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId)
			.containsExactly(document);
		var disabled = new NoticeDocumentParseScheduler(runner,jdbc,clock,
			new NoticeDocumentParseConfiguration.Properties(revision,"new-mime-policy",Duration.ofMinutes(5),
				Duration.ofSeconds(5),Duration.ofMinutes(5),Duration.ofMinutes(3),Duration.ofMinutes(30),1));
		assertThat(disabled.candidates()).isEmpty();
		UUID next = recorder.start(revision, document, 1, FILE, "new-mime-policy", T.plusSeconds(600)).runId();
		recorder.finish(next, DocumentProcessingRunRecorder.Terminal.FAILED, T.plusSeconds(601), "TEST_FAILURE", "test");
		assertThat(selected.candidates()).isEmpty();
		assertThat(counts()).containsEntry("p", 1L);
	}

	@Test
	void 확정공고의_현재포인터없는_미지원결과도_같은입력의_자동재접수에서_제외한다() {
		jdbc.update("UPDATE opportunity_revision SET revision_status='FINALIZED', finalized_at=TIMESTAMPTZ '2099-01-01T00:00:00Z' WHERE id=?", revision);
		var settings = new NoticeDocumentParseConfiguration.Properties(null,"backfill-test",Duration.ofMinutes(5),
			Duration.ofSeconds(5),Duration.ofMinutes(5),Duration.ofMinutes(3),Duration.ofMinutes(30),20,false,true,3,Duration.ofMinutes(10));
		var scheduler = new NoticeDocumentParseScheduler(org.mockito.Mockito.mock(NoticeDocumentParseRunner.class),jdbc,
			java.time.Clock.fixed(T.plusSeconds(1200),java.time.ZoneOffset.UTC),settings);
		assertThat(scheduler.finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId).contains(document);
		String job="unsupported-"+UUID.randomUUID();UUID previous=run(job,T);
		store.accept(previous,result(prs(),job,HEX_A,"NOT_PROCESSED","UNSUPPORTED_FORMAT",List.of()),null);
		recorder.finish(previous,DocumentProcessingRunRecorder.Terminal.SUCCEEDED,T.plusSeconds(1),null,null);
		// 미지원은 P로 보존되지만 현재 포인터가 없고 006은 NOT_STARTED로 남는 실제 저장 경로다.
		assertThat(extraction()).isEqualTo("NOT_STARTED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_document_current_parse WHERE document_id=?",Long.class,document)).isZero();
		assertThat(scheduler.finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId).doesNotContain(document);
		assertThat(counts()).containsEntry("p",1L);
	}

	@Test
	void 확정공고에서_형식불일치로_거절되고_AI가_지원형식으로_판정한_문서는_그_형식으로_다시_대상이_된다() {
		jdbc.update("UPDATE opportunity_revision SET revision_status='FINALIZED', finalized_at=TIMESTAMPTZ '2099-01-01T00:00:00Z' WHERE id=?", revision);
		jdbc.update("UPDATE document SET original_name='입찰공고서' WHERE id=?", document);
		jdbc.update("UPDATE stored_object SET mime_type='application/octet-stream' WHERE id=(SELECT stored_object_id FROM document WHERE id=?)", document);
		var scheduler = backfillScheduler();
		String job = "standard-notice-" + UUID.randomUUID();
		UUID previous = run(job, T);
		store.accept(previous, mismatch(job, "HWPX"), null);
		recorder.finish(previous, DocumentProcessingRunRecorder.Terminal.SUCCEEDED, T.plusSeconds(1), null, null);
		assertThat(jdbc.queryForObject("SELECT input_format FROM notice_document_parse_result WHERE document_id=?", String.class, document))
			.isEqualTo("HWPX");
		
		assertThat(scheduler.finalizedCandidates()).filteredOn(c -> c.documentId().equals(document)).singleElement()
			.satisfies(c -> {
				assertThat(c.detectedFormat()).isEqualTo("HWPX");
				assertThat(scheduler.declaredFormat(c)).isEqualTo(a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat.HWPX);
			});
		// 같은 문서도 시도 한도(3)를 넘으면 다시 고르지 않는다
		for (int i = 2; i <= 3; i++) {
			String again = "standard-notice-" + UUID.randomUUID();
			UUID next = run(again, T.plusSeconds(i));
			store.accept(next, mismatch(again, "HWPX"), null);
			recorder.finish(next, DocumentProcessingRunRecorder.Terminal.SUCCEEDED, T.plusSeconds(i), null, null);
		}
		assertThat(scheduler.finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId).doesNotContain(document);
	}

	@Test
	void 확정공고에서_형식불일치라도_AI가_지원하지_않는_형식으로_판정하면_다시_보내지_않는다() {
		jdbc.update("UPDATE opportunity_revision SET revision_status='FINALIZED', finalized_at=TIMESTAMPTZ '2099-01-01T00:00:00Z' WHERE id=?", revision);
		String job = "zip-" + UUID.randomUUID();
		UUID previous = run(job, T);
		store.accept(previous, mismatch(job, "ZIP"), null);
		recorder.finish(previous, DocumentProcessingRunRecorder.Terminal.SUCCEEDED, T.plusSeconds(1), null, null);
		assertThat(backfillScheduler().finalizedCandidates()).extracting(NoticeDocumentParseScheduler.Candidate::documentId)
			.doesNotContain(document);
	}

	private NoticeDocumentParseScheduler backfillScheduler() {
		var settings = new NoticeDocumentParseConfiguration.Properties(null, "backfill-test", Duration.ofMinutes(5),
			Duration.ofSeconds(5), Duration.ofMinutes(5), Duration.ofMinutes(3), Duration.ofMinutes(30), 20, false, true, 3,
			Duration.ofMinutes(10));
		return new NoticeDocumentParseScheduler(org.mockito.Mockito.mock(NoticeDocumentParseRunner.class), jdbc,
			java.time.Clock.fixed(T.plusSeconds(1200), java.time.ZoneOffset.UTC), settings);
	}

	/** AI가 신고 형식 불일치(DECLARED_FORMAT_MISMATCH)로 거절하며 실제 형식을 판정한 결과. */
	private VerifiedResult mismatch(String job, String detectedFormat) {
		VerifiedResult original = result(prs(), job, HEX_A, "NOT_PROCESSED", "UNSUPPORTED_FORMAT", List.of());
		var body = (tools.jackson.databind.node.ObjectNode) jsonMapper.readTree(original.rawBody());
		((tools.jackson.databind.node.ObjectNode) body.path("parsedDocument").path("coverage"))
			.putArray("reasons").addObject().put("code", "DECLARED_FORMAT_MISMATCH");
		((tools.jackson.databind.node.ObjectNode) body.path("file")).put("declaredFormat", "OTHER").put("detectedFormat", detectedFormat);
		return new VerifiedResult(jsonMapper.writeValueAsBytes(body), original.parseResultId(),
			original.resultContentSha256(), original.documentStatus(), original.coverageState(),
			original.parseIdentitySha256(), original.pipelineVersion(), original.blocksSha256());
	}

	// ---- 도우미 ----

	private String schema() {
		return jdbc.queryForObject("SELECT current_schema()", String.class);
	}

	private String extraction() {
		return jdbc.queryForObject("SELECT extraction_status FROM document WHERE id = ?", String.class, document);
	}

	private Map<String, Object> counts() {
		return jdbc.queryForMap("""
			SELECT (SELECT count(*) FROM notice_document_parse_result WHERE document_id = :d) AS p,
			       (SELECT count(*) FROM notice_parse_block WHERE document_id = :d) AS b,
			       (SELECT count(*) FROM evidence_span WHERE document_id = :d) AS s
			""".replace(":d", "'" + document + "'"));
	}

	private UUID run(String aiJobId, Instant startedAt) {
		UUID run = recorder.start(revision, document, 1, FILE, "test-policy", startedAt).runId();
		assertThat(recorder.markProcessing(run, aiJobId, startedAt, startedAt.plus(Duration.ofMinutes(1)))).isTrue();
		return run;
	}

	private static String prs() {
		return "prs-" + UUID.randomUUID().toString().replace("-", "");
	}

	private static List<Map<String, Object>> v1Blocks() {
		return List.of(block("b-0001", "TEXT", "입찰 참가자격", 1), block("b-0002", "TEXT", "   ", 2),
			block("b-0003", "TABLE_CELL", "용역 기간: 6개월", 3));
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

	private VerifiedResult result(String prs, String aiJobId, String contentSha, String coverage, String status,
		List<Map<String, Object>> blocks) {
		return result(prs, aiJobId, contentSha, coverage, status, blocks, FILE);
	}

	private VerifiedResult result(String prs, String aiJobId, String contentSha, String coverage, String status,
		List<Map<String, Object>> blocks, String fileHash) {
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseResultId", prs);
		parsed.put("fileSha256", fileHash);
		parsed.put("documentStatus", status);
		parsed.put("coverage", Map.of("state", coverage, "missingUnits", List.of(), "reasons", List.of()));
		parsed.put("blocks", blocks);
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", aiJobId);
		envelope.put("file", Map.of("sha256", fileHash, "detectedFormat", "PDF"));
		envelope.put("parsedDocument", parsed);
		byte[] raw = jsonMapper.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		return new VerifiedResult(raw, prs, contentSha, DocumentStatus.valueOf(status), coverage, HEX_A, "pipe-1", HEX_B);
	}
}
