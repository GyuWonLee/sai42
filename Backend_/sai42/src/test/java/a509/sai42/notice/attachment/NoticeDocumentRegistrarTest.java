package a509.sai42.notice.attachment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.support.IntegrationTest;

/**
 * 규격서 문서 등록(006 PENDING·032 연결)의 버전 보호와 재기록 규칙을 실제 DB로 확인한다. 수집 경로 연결은
 * {@code NoticeCollectionRevisionStorageTest}가 검증한다.
 */
@IntegrationTest
class NoticeDocumentRegistrarTest {

	private static final Instant T = Instant.parse("2026-11-04T00:00:00Z");

	@Autowired
	NoticeDocumentRegistrar registrar;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 같은_버전에_같은_원천을_다시_쓰면_기존_행을_돌려주고_다른_값이면_덮어쓰지_않고_거절한다() {
		UUID revisionId = revision("DRAFT");
		UUID call = IdGenerator.newId();
		NoticeDocumentRegistrar.Result first = tx.execute(status -> registrar.register(revisionId, item("a.hwp"), call, 0));
		NoticeDocumentRegistrar.Result again = tx.execute(status -> registrar.register(revisionId, item("a.hwp"), call, 0));

		assertThat(first.registered()).singleElement().satisfies(r -> assertThat(r.created()).isTrue());
		assertThat(again.registered()).singleElement().satisfies(r -> {
			assertThat(r.created()).isFalse();
			assertThat(r.documentId()).isEqualTo(first.registered().getFirst().documentId());
		});
		assertThatThrownBy(() -> tx.execute(status -> registrar.register(revisionId, item("b.hwp"), call, 0)))
			.isInstanceOf(IllegalStateException.class);
		assertThat(jdbc.queryForObject("SELECT original_name FROM document WHERE opportunity_revision_id = ?",
			String.class, revisionId)).isEqualTo("a.hwp");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_attachment WHERE opportunity_revision_id = ?",
			Integer.class, revisionId)).isEqualTo(1);
	}

	@Test
	void 확정된_버전에는_등록하지_않고_트랜잭션_밖_호출은_거절한다() {
		UUID finalized = revision("FINALIZED");
		assertThatThrownBy(() -> tx.execute(status -> registrar.register(finalized, item("a.hwp"), IdGenerator.newId(), 0)))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> registrar.register(revision("DRAFT"), item("a.hwp"), IdGenerator.newId(), 0))
			.isInstanceOf(IllegalTransactionStateException.class);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM document WHERE opportunity_revision_id = ?", Integer.class,
			finalized)).isZero();
	}

	@Test
	void 파일명이나_URL_하나만_있는_규격서는_등록하지_않고_건너뛴_번호로_알린다() {
		UUID revisionId = revision("DRAFT");
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("ntceSpecFileNm2", "이름만.pdf");
		item.put("ntceSpecDocUrl3", "https://www.g2b.go.kr/file?seq=3");
		item.put("ntceSpecFileNm4", " ");
		item.put("ntceSpecDocUrl4", "");

		NoticeDocumentRegistrar.Result result = tx.execute(status ->
			registrar.register(revisionId, item, IdGenerator.newId(), 0));

		assertThat(result.registered()).isEmpty();
		assertThat(result.skippedSlots()).containsExactly(2, 3);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM document WHERE opportunity_revision_id = ?", Integer.class,
			revisionId)).isZero();
	}

	@Test
	void 표준_공고서는_대체_이름으로_006에_등록하고_032_이름은_비워_두며_다시_써도_같은_행이다() {
		UUID revisionId = revision("DRAFT");
		UUID call = IdGenerator.newId();
		Map<String, Object> item = item("과업지시서.hwp");
		item.put("stdNtceDocUrl", "https://www.g2b.go.kr/std?seq=7");

		NoticeDocumentRegistrar.Result first = tx.execute(status -> registrar.register(revisionId, item, call, 0));
		NoticeDocumentRegistrar.Result again = tx.execute(status -> registrar.register(revisionId, item, call, 0));

		assertThat(first.registered()).extracting(NoticeDocumentRegistrar.Registered::slot).containsExactly(0, 1);
		assertThat(again.registered()).extracting(NoticeDocumentRegistrar.Registered::created).containsOnly(false);
		assertThat(jdbc.queryForMap("""
			SELECT document_role, original_name, source_url, jsonb_array_length(source_refs_json) AS refs,
			       source_refs_json -> 0 ->> 'source_field_path' AS path, download_status
			FROM document WHERE opportunity_revision_id = ? AND source_document_key = 'stdNtceDocUrl'
			""", revisionId)).containsEntry("document_role", "STANDARD_NOTICE").containsEntry("original_name", "표준공고서")
			.containsEntry("source_url", "https://www.g2b.go.kr/std?seq=7").containsEntry("refs", 1)
			.containsEntry("path", "/stdNtceDocUrl").containsEntry("download_status", "PENDING");
		assertThat(jdbc.queryForMap("""
			SELECT source_attachment_no, attachment_role, original_name FROM notice_attachment
			WHERE opportunity_revision_id = ? AND canonical_item_id = 'attachment/STANDARD_NOTICE/0'
			""", revisionId)).containsEntry("source_attachment_no", "0").containsEntry("attachment_role", "STANDARD_NOTICE")
			.containsEntry("original_name", null);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM document WHERE opportunity_revision_id = ?", Integer.class,
			revisionId)).isEqualTo(2);
	}

	private static Map<String, Object> item(String fileName) {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("ntceSpecDocUrl1", "https://www.g2b.go.kr/file?seq=1");
		item.put("ntceSpecFileNm1", fileName);
		return item;
	}

	private UUID revision(String status) {
		UUID opportunityId = IdGenerator.newId();
		String noticeNo = "R26DOC" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunityId, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		UUID revisionId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version,
			    structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '테스트', 'test', 'test', ?, 'cn', '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"RUNNING","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?)
			""", revisionId, opportunityId, "in-" + revisionId, status,
			"FINALIZED".equals(status) ? Timestamp.from(T) : null);
		return revisionId;
	}
}
