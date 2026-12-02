package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.version.NoticeRevisionWriter.CreatedRevision;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftRevision;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 003 DRAFT 생성 + 015 seq=1 초기 전이가 한 트랜잭션으로 묶이고, DRAFT 생성에서는 139를 만들지 않는지 실제 DB로 검증한다
 * (139는 DRAFT→FINALIZED 전이 때 기록 — {@link NoticeRevisionFinalizerTest}).
 * 해시·canonical 값은 테스트 전용 문자열이며 계산 규칙을 뜻하지 않는다.
 */
@IntegrationTest
class NoticeRevisionWriterTest {

	private static final Instant T = Instant.parse("2026-11-03T18:00:00Z");
	private static final QualityState INITIAL = new QualityState("NOT_READY", "RUNNING", "NOT_STARTED", "NOT_STARTED",
		"UNREVIEWED");

	@Autowired
	NoticeRevisionWriter writer;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 새_버전은_003_DRAFT와_015_초기_전이를_한_트랜잭션에_만들고_139는_만들지_않으며_revision_no를_MAX_1로_발급한다() {
		UUID opportunityId = opportunity();

		CreatedRevision first = transactionTemplate.execute(status -> writer.createDraft(draft(opportunityId, "000", "in-1")));
		CreatedRevision second = transactionTemplate.execute(status -> writer.createDraft(draft(opportunityId, "001", "in-2")));

		assertThat(first.revisionNo()).isEqualTo(1L);
		assertThat(second.revisionNo()).isEqualTo(2L);
		Map<String, Object> revision = jdbc.queryForMap("SELECT * FROM opportunity_revision WHERE id = ?", first.revisionId());
		assertThat(revision.get("revision_status")).isEqualTo("DRAFT");
		assertThat(revision.get("source_notice_order")).isEqualTo("000");
		assertThat(revision.get("current_transition_seq")).isEqualTo(1L);
		assertThat(revision.get("overall_status")).isEqualTo("NOT_READY");
		assertThat(revision.get("history_completeness")).isEqualTo("UNKNOWN");
		assertThat(json(revision.get("quality_state_json"))).isEqualTo(INITIAL.stateJson());
		assertThat(revision.get("finalized_at")).isNull();

		Map<String, Object> transition = jdbc.queryForMap("SELECT * FROM processing_run WHERE id = ?", first.transitionRunId());
		assertThat(transition.get("opportunity_revision_id")).isEqualTo(first.revisionId());
		assertThat(transition.get("transition_seq")).isEqualTo(1L);
		assertThat(transition.get("previous_quality_json").toString()).isEqualTo("{\"initial\": true}");
		assertThat(json(transition.get("next_quality_json"))).isEqualTo(INITIAL.envelope());
		assertThat(transition.get("reason_code")).isEqualTo("REVISION_CREATED");

		// DRAFT 생성 시점에는 139가 없다(BE3 회신 2026-11-04: FINALIZED 전이 TX에서 기록)
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_outbox_events WHERE opportunity_id = ?",
			Integer.class, opportunityId)).isZero();
	}

	@Test
	void 후속_단계가_실패하면_003_015_모두_남지_않는다() {
		UUID opportunityId = opportunity();

		assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
			writer.createDraft(draft(opportunityId, "000", "in-1"));
			throw new IllegalStateException("페이지 커밋 실패");
		})).isInstanceOf(IllegalStateException.class);

		assertThat(jdbc.queryForObject("SELECT count(*) FROM opportunity_revision WHERE opportunity_id = ?",
			Integer.class, opportunityId)).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM notice_outbox_events WHERE opportunity_id = ?",
			Integer.class, opportunityId)).isZero();
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM processing_run r JOIN opportunity_revision v ON v.id = r.opportunity_revision_id
			WHERE v.opportunity_id = ?
			""", Integer.class, opportunityId)).isZero();
	}

	@Test
	void 같은_공고_차수_입력_해시_구조_버전은_두_번_만들_수_없고_findSameInput으로_먼저_찾는다() {
		UUID opportunityId = opportunity();
		CreatedRevision created = transactionTemplate.execute(status -> writer.createDraft(draft(opportunityId, "000", "same")));

		String same = NoticeRevisionIdempotencyTest.testInput("same").inputHash();
		assertThat(writer.findSameInput(opportunityId, "000", same, "test")).hasValueSatisfying(existing -> {
			assertThat(existing.revisionId()).isEqualTo(created.revisionId());
			assertThat(existing.revisionNo()).isEqualTo(1L);
			assertThat(existing.revisionStatus()).isEqualTo("DRAFT");
		});
		assertThat(writer.findSameInput(opportunityId, "000", NoticeRevisionIdempotencyTest.testInput("other").inputHash(),
			"test")).isEmpty();
		assertThat(writer.findSameInput(opportunityId, "001", same, "test")).isEmpty();
		assertThatThrownBy(() -> transactionTemplate.execute(status -> writer.createDraft(draft(opportunityId, "000", "same"))))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM opportunity_revision WHERE opportunity_id = ?",
			Integer.class, opportunityId)).isEqualTo(1);
	}

	@Test
	void 없는_공고에는_버전을_만들지_않는다() {
		assertThatThrownBy(() -> transactionTemplate.execute(status -> writer.createDraft(draft(IdGenerator.newId(), "000", "x"))))
			.isInstanceOf(IllegalArgumentException.class);
	}

	private static DraftRevision draft(UUID opportunityId, String order, String inputHash) {
		return new DraftRevision(opportunityId, order, null, "용역", "테스트 공고 " + inputHash, T,
			NoticeRevisionIdempotencyTest.testInput(inputHash), "test", "cn-" + inputHash, Map.of("title", "테스트 공고"),
			List.of(), INITIAL, T);
	}

	private UUID opportunity() {
		UUID id = IdGenerator.newId();
		String noticeNo = "R26RVW" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		return id;
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> json(Object pgObject) {
		return jsonMapper.readValue(pgObject.toString(), Map.class);
	}
}
