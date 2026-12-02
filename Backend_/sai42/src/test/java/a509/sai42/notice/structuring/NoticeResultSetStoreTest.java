package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.structuring.NoticeResultSetStore.Area;
import a509.sai42.notice.structuring.NoticeResultSetStore.Input;
import a509.sai42.notice.structuring.NoticeResultSetStore.InputRef;
import a509.sai42.notice.structuring.NoticeResultSetStore.Outcome;
import a509.sai42.notice.structuring.NoticeResultSetStore.Requirement;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.support.IntegrationTest;

/** DB-03 2부 M1: 015 구조화 시도·R·RI·R-영역·011과 DB 보호를 실제 DB로 확인한다. */
@IntegrationTest
class NoticeResultSetStoreTest {

	private static final Instant T = Instant.parse("2026-11-07T01:00:00Z");
	private static final String SHA = "a".repeat(64);

	@Autowired
	NoticeResultSetStore store;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 시도_열기_항목_기록_봉인까지_하고_봉인_뒤에는_바꿀_수_없다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		var attempt = store.startAttempt(revision, "structuring/v1", List.of(new InputRef("BODY", "fp-body")), T);
		assertThat(attempt.attemptNo()).isEqualTo(1);
		assertThat(store.markProcessing(attempt.runId(), "job-" + attempt.runId(), T)).isTrue();

		UUID set = store.open(revision, attempt.runId(), aiSpec("res-" + attempt.runId(), SHA), List.of(body()));
		UUID task = IdGenerator.newId();
		int stored = store.storeItems(set, List.of(new Outcome("BODY", "PROCESSED", true, Map.of())),
			List.of(new Area("TASK", "SUCCEEDED", 2), new Area("EVALUATION", "NOT_FOUND_IN_PROCESSED_INPUT", 0)),
			List.of(new Requirement(task, null, "task/1", 0, "TASK", "시스템 구축", "통합 플랫폼 구축", true, "/tasks/0"),
				new Requirement(IdGenerator.newId(), task, "deliverable/1", 0, "DELIVERABLE", "완료 보고서", "최종 보고서 제출",
					true, "/tasks/0/deliverables/0")));
		assertThat(stored).isEqualTo(2);

		assertThat(store.seal(set, "content-1")).isEqualTo("SEALED");
		assertThat(store.seal(set, "content-1")).isEqualTo("ALREADY_SEALED");
		assertThat(jdbc.queryForObject("SELECT set_status FROM notice_result_set WHERE id = ?", String.class, set))
			.isEqualTo("SEALED");
		assertThatThrownBy(() -> store.storeItems(set, List.of(), List.of(new Area("OVERVIEW", "SUCCEEDED", 1)), List.of()))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> store.discard(set, "늦게 버림")).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("UPDATE requirement SET title = '바꿈' WHERE id = ?", task))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("DELETE FROM notice_result_set WHERE id = ?", set))
			.isInstanceOf(DataAccessException.class);
	}

	@Test
	void 결과가_없는_입력이_있거나_최상위_순서가_겹치면_봉인하지_않는다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID missing = store.open(revision, null, normalizerSpec(), List.of(body()));
		assertThatThrownBy(() -> store.seal(missing, "h")).isInstanceOf(DataAccessException.class);

		UUID dup = store.open(revision, null, normalizerSpec(), List.of());
		store.storeItems(dup, List.of(), List.of(), List.of(
			new Requirement(IdGenerator.newId(), null, "t1", 0, "TASK", "a", "a", true, "/a"),
			new Requirement(IdGenerator.newId(), null, "t2", 0, "TASK", "b", "b", true, "/b")));
		assertThatThrownBy(() -> store.seal(dup, "h")).isInstanceOf(DataAccessException.class);
		assertThat(store.discard(dup, "순서 중복")).isTrue();
		assertThat(store.discard(dup, "순서 중복")).isFalse();
	}

	@Test
	void 확정_전_버전과_신청_단위_버전에는_결과_세트를_만들지_않는다() {
		UUID draft = revision(opportunity("ANNOUNCEMENT"), "DRAFT");
		UUID unit = revision(opportunity("APPLICATION_UNIT"), "FINALIZED");

		assertThatThrownBy(() -> store.open(draft, null, normalizerSpec(), List.of())).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> store.open(unit, null, normalizerSpec(), List.of())).isInstanceOf(DataAccessException.class);
	}

	@Test
	void 같은_AI_결과를_다시_받으면_같은_지문은_기존_세트_다른_지문은_거절한다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		var attempt = store.startAttempt(revision, "structuring/v1", List.of(), T);
		store.markProcessing(attempt.runId(), "job-x-" + attempt.runId(), T);
		String resultId = "res-x-" + attempt.runId();
		UUID first = store.open(revision, attempt.runId(), aiSpec(resultId, SHA), List.of());

		assertThat(store.open(revision, attempt.runId(), aiSpec(resultId, SHA), List.of())).isEqualTo(first);
		assertThatThrownBy(() -> store.open(revision, attempt.runId(), aiSpec(resultId, "b".repeat(64)), List.of()))
			.isInstanceOf(DataAccessException.class);
	}

	@Test
	void 실행_중인_구조화_시도는_버전마다_하나이고_끝나면_다음_번호로_다시_시작한다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		var first = store.startAttempt(revision, "structuring/v1", List.of(), T);

		assertThatThrownBy(() -> store.startAttempt(revision, "structuring/v1", List.of(), T))
			.isInstanceOf(DataAccessException.class);
		assertThat(store.finishAttempt(first.runId(), "FAILED", T, "MODEL_TIMEOUT", null)).isTrue();
		assertThat(store.startAttempt(revision, "structuring/v1", List.of(), T).attemptNo()).isEqualTo(2);
	}

	@Test
	void 제출_서류_평가_항목을_R에_기록하고_봉인_뒤에는_바꿀_수_없으며_같은_버전의_다른_R에도_같은_item_id를_쓸_수_있다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		UUID first = store.open(revision, null, normalizerSpec(), List.of());
		UUID doc = IdGenerator.newId();
		assertThat(store.storeRows(first, NoticeResultSetStore.ItemTable.SUBMISSION_REQUIREMENT, List.of(Map.of(
			"id", doc.toString(), "item_id", "submission/1", "title", "사업자등록증", "is_required", true, "requiredness", "MANDATORY",
			"submission_phase", "BID", "canonical_path", "/submissions/0")))).isEqualTo(1);
		assertThat(store.storeRows(first, NoticeResultSetStore.ItemTable.EVALUATION_CRITERION, List.of(Map.of(
			"id", IdGenerator.newId().toString(), "item_id", "evaluation/1", "criterion_order", 0, "title", "기술 평가",
			"canonical_path", "/evaluation/0")))).isEqualTo(1);
		store.seal(first, "h1");

		assertThatThrownBy(() -> jdbc.update("UPDATE submission_requirements SET title = '바꿈' WHERE id = ?", doc))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("DELETE FROM submission_requirements WHERE id = ?", doc))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> store.storeRows(first, NoticeResultSetStore.ItemTable.SUBMISSION_REQUIREMENT,
			List.of(Map.of("id", IdGenerator.newId().toString(), "item_id", "submission/2", "title", "x",
				"is_required", true, "requiredness", "MANDATORY", "submission_phase", "BID", "canonical_path", "/s/1"))))
			.isInstanceOf(DataAccessException.class);

		UUID second = store.open(revision, null, normalizerSpec(), List.of());
		assertThat(store.storeRows(second, NoticeResultSetStore.ItemTable.SUBMISSION_REQUIREMENT, List.of(Map.of(
			"id", IdGenerator.newId().toString(), "item_id", "submission/1", "title", "사업자등록증", "is_required", true, "requiredness", "MANDATORY",
			"submission_phase", "BID", "canonical_path", "/submissions/0")))).isEqualTo(1);
		assertThat(jdbc.queryForObject("SELECT result_set_id FROM submission_requirements WHERE id = ?", UUID.class, doc))
			.isEqualTo(first);
	}

	@Test
	void 세트에_속하지_않은_기존_항목은_전처럼_버전마다_item_id가_하나다() {
		UUID revision = revision(opportunity("ANNOUNCEMENT"), "FINALIZED");
		String insert = """
			INSERT INTO submission_requirements (id, opportunity_revision_id, item_id, title, is_required, requiredness, submission_phase,
			                                     canonical_path)
			VALUES (?, ?, 'legacy/1', '서류', true, 'MANDATORY', 'BID', '/s/0')
			""";
		jdbc.update(insert, IdGenerator.newId(), revision);
		assertThatThrownBy(() -> jdbc.update(insert, IdGenerator.newId(), revision)).isInstanceOf(DataAccessException.class);
	}

	// ---- 도우미 ----

	private static Input body() {
		return new Input("BODY", "BODY", null, null, null, "fp-body", Map.of());
	}

	private static SetSpec aiSpec(String resultId, String sha) {
		return new SetSpec("AI_STRUCTURING", "ai-1", "structuring-result/v1", Map.of("pipeline", "p1"), resultId, sha);
	}

	private static SetSpec normalizerSpec() {
		return new SetSpec("BE2_NORMALIZER", "be2-1", "structuring-result/v1", Map.of(), null, null);
	}

	private UUID opportunity(String unitType) {
		UUID id = IdGenerator.newId();
		String key = "R26RS" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), unitType, key,
			"APPLICATION_UNIT".equals(unitType) ? "DEFAULT" : "");
		return id;
	}

	private UUID revision(UUID opportunityId, String status) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '구조화 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?)
			""", id, opportunityId, "in-" + id, "cn-" + id, status,
			"FINALIZED".equals(status) ? Timestamp.from(T) : null);
		return id;
	}
}
