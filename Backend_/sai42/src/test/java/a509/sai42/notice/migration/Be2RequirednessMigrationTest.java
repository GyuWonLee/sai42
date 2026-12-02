package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.structuring.NoticeResultSetStore;
import a509.sai42.notice.structuring.NoticeResultSetStore.Area;
import a509.sai42.notice.structuring.NoticeResultSetStore.Input;
import a509.sai42.notice.structuring.NoticeResultSetStore.Outcome;
import a509.sai42.notice.structuring.NoticeResultSetStore.Requirement;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.support.IntegrationTest;

/** V202611071400_02: 011 requiredness·required_condition, 106 required_condition. */
@IntegrationTest
class Be2RequirednessMigrationTest {

	private static final Instant T = Instant.parse("2026-11-07T02:00:00Z");

	@Autowired
	NoticeResultSetStore store;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 필수_여부를_저장하고_모르면_UNKNOWN이며_조건부는_조건_원문이_있어야_한다() {
		UUID set = openSet();
		UUID conditional = IdGenerator.newId();
		UUID unknown = IdGenerator.newId();
		store.storeItems(set, List.of(new Outcome("BODY", "PROCESSED", true, Map.of())),
			List.of(new Area("TASK", "SUCCEEDED", 2)), List.of(
				new Requirement(conditional, null, "t1", 0, "TASK", "공동 과업", "공동수급 시 수행", false, "/tasks/0",
					"CONDITIONAL", "공동수급 시"),
				new Requirement(unknown, null, "t2", 1, "TASK", "과업", "과업 내용", false, "/tasks/1")));

		assertThat(jdbc.queryForObject("SELECT requiredness || ':' || required_condition FROM requirement WHERE id = ?",
			String.class, conditional)).isEqualTo("CONDITIONAL:공동수급 시");
		assertThat(jdbc.queryForObject("SELECT requiredness FROM requirement WHERE id = ?", String.class, unknown))
			.isEqualTo("UNKNOWN");

		UUID other = openSet();
		assertThatThrownBy(() -> store.storeItems(other, List.of(), List.of(), List.of(
			new Requirement(IdGenerator.newId(), null, "t3", 0, "TASK", "과업", "내용", false, "/tasks/0",
				"CONDITIONAL", null)))).hasMessageContaining("ck_requirement_conditional_condition");
		assertThatThrownBy(() -> store.storeItems(other, List.of(), List.of(), List.of(
			new Requirement(IdGenerator.newId(), null, "t4", 0, "TASK", "과업", "내용", true, "/tasks/0",
				"MANDATORY", "조건")))).hasMessageContaining("ck_requirement_condition_only_conditional");
	}

	/** V202611072100_02: 106 requiredness — 조건 원문은 CONDITIONAL(필수)·OPTIONAL(조건부 선택)에만, is_required는 MANDATORY·CONDITIONAL일 때만. */
	@Test
	void 제출_서류_조건_원문은_조건부_필수와_조건부_선택에만_두고_is_required와_맞아야_한다() {
		UUID revision = revision();
		String insert = """
			INSERT INTO submission_requirements (id, opportunity_revision_id, item_id, title, is_required, requiredness,
			    submission_phase, canonical_path, required_condition) VALUES (?, ?, ?, '서류', ?, ?, 'BID', ?, ?)
			""";
		jdbc.update(insert, IdGenerator.newId(), revision, "s1", true, "CONDITIONAL", "/s1", "공동수급 시");
		jdbc.update(insert, IdGenerator.newId(), revision, "s2", true, "MANDATORY", "/s2", null);
		jdbc.update(insert, IdGenerator.newId(), revision, "s3", false, "OPTIONAL", "/s3", null);
		jdbc.update(insert, IdGenerator.newId(), revision, "s4", false, "UNKNOWN", "/s4", null);
		jdbc.update(insert, IdGenerator.newId(), revision, "s5", false, "OPTIONAL", "/s5", "소기업인 경우");

		assertThatThrownBy(() -> jdbc.update(insert, IdGenerator.newId(), revision, "x1", true, "CONDITIONAL", "/x1", null))
			.hasMessageContaining("ck_submission_requirements_conditional_condition");
		assertThatThrownBy(() -> jdbc.update(insert, IdGenerator.newId(), revision, "x2", true, "MANDATORY", "/x2", "조건"))
			.hasMessageContaining("ck_submission_requirements_condition_allowed");
		assertThatThrownBy(() -> jdbc.update(insert, IdGenerator.newId(), revision, "x6", false, "UNKNOWN", "/x6", "조건"))
			.hasMessageContaining("ck_submission_requirements_condition_allowed");
		assertThatThrownBy(() -> jdbc.update(insert, IdGenerator.newId(), revision, "x7", false, "OPTIONAL", "/x7", " "))
			.hasMessageContaining("ck_submission_requirements_condition_allowed");
		assertThatThrownBy(() -> jdbc.update(insert, IdGenerator.newId(), revision, "x3", true, "UNKNOWN", "/x3", null))
			.hasMessageContaining("ck_submission_requirements_required_matches");
		assertThatThrownBy(() -> jdbc.update(insert, IdGenerator.newId(), revision, "x4", false, "MANDATORY", "/x4", null))
			.hasMessageContaining("ck_submission_requirements_required_matches");
		assertThatThrownBy(() -> jdbc.update(insert, IdGenerator.newId(), revision, "x5", false, "REQUIRED", "/x5", null))
			.hasMessageContaining("d_requirement_requiredness");
	}

	@Test
	void 결과_세트로_쓰는_제출_서류에_필수_여부가_없으면_UNKNOWN이고_필수로_두려면_값을_줘야_한다() {
		UUID set = openSet();
		UUID unknown = IdGenerator.newId();
		UUID mandatory = IdGenerator.newId();
		store.storeRows(set, NoticeResultSetStore.ItemTable.SUBMISSION_REQUIREMENT, List.of(
			Map.of("id", unknown.toString(), "item_id", "s1", "title", "서류", "is_required", false,
				"submission_phase", "BID", "canonical_path", "/s1"),
			Map.of("id", mandatory.toString(), "item_id", "s2", "title", "서류", "is_required", true,
				"requiredness", "MANDATORY", "submission_phase", "BID", "canonical_path", "/s2")));

		assertThat(jdbc.queryForObject("SELECT requiredness FROM submission_requirements WHERE id = ?", String.class,
			unknown)).isEqualTo("UNKNOWN");
		assertThat(jdbc.queryForObject("SELECT requiredness FROM submission_requirements WHERE id = ?", String.class,
			mandatory)).isEqualTo("MANDATORY");
		assertThatThrownBy(() -> store.storeRows(set, NoticeResultSetStore.ItemTable.SUBMISSION_REQUIREMENT, List.of(
			Map.of("id", IdGenerator.newId().toString(), "item_id", "s3", "title", "서류", "is_required", true,
				"submission_phase", "BID", "canonical_path", "/s3"))))
			.hasMessageContaining("ck_submission_requirements_required_matches");
	}

	private UUID openSet() {
		return store.open(revision(), null, new SetSpec("BE2_NORMALIZER", "be2-1", "structuring-result/v1", Map.of(),
			null, null), List.of(new Input("BODY", "BODY", null, null, null, "fp", Map.of())));
	}

	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26RQ" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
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
			VALUES (?, ?, 1, '000', '필수 여부', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, Timestamp.from(T));
		return id;
	}
}
