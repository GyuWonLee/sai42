package a509.sai42.notice.quality;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.quality.QualityTransitionService.Actor;
import a509.sai42.notice.quality.QualityTransitionService.Reason;
import a509.sai42.notice.quality.QualityTransitionService.Transition;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 015 품질 전이 기록과 003 현재 품질 일치(서비스 구현)를 실제 DB로 검증한다. 003 값은 테스트 전용이다.
 */
@IntegrationTest
class QualityTransitionServiceTest {

	private static final Instant T = Instant.parse("2026-11-03T18:00:00Z");
	private static final QualityState INITIAL = new QualityState("NOT_READY", "RUNNING", "NOT_STARTED", "NOT_STARTED",
		"UNREVIEWED");
	private static final QualityState COLLECTED = new QualityState("NOT_READY", "SUCCEEDED", "NOT_STARTED",
		"NOT_STARTED", "UNREVIEWED");
	private static final Actor ACTOR = new Actor(Actor.Type.SYSTEM, "test");
	private static final Reason REASON = new Reason("TEST", "테스트");

	@Autowired
	QualityTransitionService service;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 게시_차단_사유는_코드만_넘기고_검수_반려_철회_외에는_품질_하향이다() {
		assertThat(QualityTransitionService.blockReasonCode(new Reason("NOTICE_REVIEW_REJECTED", "운영자 메모")))
			.isEqualTo("NOTICE_REVIEW_REJECTED");
		assertThat(QualityTransitionService.blockReasonCode(new Reason("NOTICE_REVIEW_REVOKED", "운영자 메모")))
			.isEqualTo("NOTICE_REVIEW_REVOKED");
		assertThat(QualityTransitionService.blockReasonCode(new Reason("REVISION_FINALIZED", "봉인")))
			.isEqualTo("QUALITY_DOWNGRADE");
		assertThat(QualityTransitionService.blockReasonCode(null)).isEqualTo("QUALITY_DOWNGRADE");
		// BE3 제안 형식: 대문자·숫자·밑줄, 64자 이하
		for (String code : java.util.List.of("NOTICE_REVIEW_REJECTED", "NOTICE_REVIEW_REVOKED", "QUALITY_DOWNGRADE")) {
			assertThat(code).matches("^[A-Z0-9_]{1,64}$");
		}
	}

	@Test
	void 초기_전이는_seq1_초기_봉투로_기록되고_003_품질과_같아야_한다() {
		UUID revisionId = revision(INITIAL);

		UUID runId = transactionTemplate.execute(status -> service.recordInitial(revisionId, INITIAL, ACTOR, REASON,
			"notice-quality/v1", T));

		Map<String, Object> row = run(runId);
		assertThat(row.get("event_type")).isEqualTo("QUALITY_TRANSITION");
		assertThat(row.get("transition_seq")).isEqualTo(1L);
		assertThat(row.get("idempotency_key")).isEqualTo("revision-created:" + revisionId);
		assertThat(row.get("previous_quality_json").toString()).isEqualTo("{\"initial\": true}");
		assertThat(json(row.get("next_quality_json"))).isEqualTo(INITIAL.envelope());
		assertThat(row.get("run_type")).isNull();
		assertThat(row.get("run_status")).isNull();
		assertThat(row.get("document_id")).isNull();
		assertThat(row.get("actor_type")).isEqualTo("SYSTEM");
		assertThat(service.current(revisionId)).isEqualTo(INITIAL);

		// 003 현재 품질과 다른 봉투로는 초기 전이를 기록할 수 없다
		UUID other = revision(INITIAL);
		assertThatThrownBy(() -> transactionTemplate.execute(status -> service.recordInitial(other, COLLECTED, ACTOR,
			REASON, "notice-quality/v1", T))).isInstanceOf(IllegalStateException.class);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM processing_run WHERE opportunity_revision_id = ?",
			Integer.class, other)).isZero();
	}

	@Test
	void 전이는_seq를_올리고_이전_품질을_previous로_남기며_003_현재_품질을_같은_값으로_바꾼다() {
		UUID revisionId = revision(INITIAL);
		transactionTemplate.execute(status -> service.recordInitial(revisionId, INITIAL, ACTOR, REASON, "p", T));

		Transition transition = transactionTemplate.execute(status -> service.transition(revisionId, COLLECTED,
			"collected:1", ACTOR, REASON, "p", T.plusSeconds(60)));

		assertThat(transition.created()).isTrue();
		assertThat(transition.seq()).isEqualTo(2L);
		Map<String, Object> row = run(transition.runId());
		assertThat(json(row.get("previous_quality_json"))).isEqualTo(INITIAL.envelope());
		assertThat(json(row.get("next_quality_json"))).isEqualTo(COLLECTED.envelope());
		Map<String, Object> revision = jdbc.queryForMap("SELECT * FROM opportunity_revision WHERE id = ?", revisionId);
		assertThat(revision.get("overall_status")).isEqualTo("NOT_READY");
		assertThat(revision.get("current_transition_seq")).isEqualTo(2L);
		assertThat(json(revision.get("quality_state_json"))).isEqualTo(COLLECTED.stateJson());
		assertThat(service.current(revisionId)).isEqualTo(COLLECTED);

		// 같은 멱등 키는 기존 전이를 돌려주고 seq를 올리지 않는다
		Transition again = transactionTemplate.execute(status -> service.transition(revisionId, COLLECTED,
			"collected:1", ACTOR, REASON, "p", T.plusSeconds(120)));
		assertThat(again.created()).isFalse();
		assertThat(again.runId()).isEqualTo(transition.runId());
		assertThat(jdbc.queryForObject("SELECT current_transition_seq FROM opportunity_revision WHERE id = ?",
			Long.class, revisionId)).isEqualTo(2L);
	}

	@Test
	void 전이_트랜잭션이_롤백되면_015와_003_모두_이전_상태다() {
		UUID revisionId = revision(INITIAL);
		transactionTemplate.execute(status -> service.recordInitial(revisionId, INITIAL, ACTOR, REASON, "p", T));

		assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
			service.transition(revisionId, COLLECTED, "collected:1", ACTOR, REASON, "p", T);
			throw new IllegalStateException("후속 적재 실패");
		})).isInstanceOf(IllegalStateException.class);

		assertThat(service.current(revisionId)).isEqualTo(INITIAL);
		assertThat(jdbc.queryForObject("SELECT count(*) FROM processing_run WHERE opportunity_revision_id = ?",
			Integer.class, revisionId)).isEqualTo(1);
	}

	@Autowired
	org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate namedJdbc;

	@Autowired
	ChildQualityTransitionMirror childMirror;

	@Autowired
	a509.sai42.notice.outbox.NoticeReadyEventRecorder readyEvents;

	@Test
	void 차단_스위치를_켜면_게시_불가_전이에서_체인_잠금_뒤_BE3_차단_함수를_같은_TX로_부른다() {
		UUID revisionId = revision(INITIAL);
		transactionTemplate.execute(status -> service.recordInitial(revisionId, INITIAL, ACTOR, REASON, "p", T));
		QualityDowngradeBlocker blocker = new QualityDowngradeBlocker(namedJdbc, jsonMapper, true);
		QualityTransitionService blocking = new QualityTransitionService(namedJdbc, jsonMapper, childMirror, readyEvents,
			blocker);

		// NOT_READY는 게시 불가 → sp_block_recommendations가 seq·015 일치를 검사하고(추천 없음) 0을 돌려준다
		Transition transition = transactionTemplate.execute(status -> blocking.transition(revisionId, COLLECTED,
			"collected:block", ACTOR, REASON, "p", T));

		assertThat(transition.seq()).isEqualTo(2);
		assertThat(service.current(revisionId)).isEqualTo(COLLECTED);
		assertThat(blocker.enabled()).isTrue();
		assertThat(new QualityDowngradeBlocker(namedJdbc, jsonMapper, false).blockIfDenied(revisionId, 2, COLLECTED, "x"))
			.isZero();
	}

	private Map<String, Object> run(UUID id) {
		return jdbc.queryForMap("SELECT * FROM processing_run WHERE id = ?", id);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> json(Object pgObject) {
		return jsonMapper.readValue(pgObject.toString(), Map.class);
	}

	private UUID revision(QualityState quality) {
		UUID opportunityId = IdGenerator.newId();
		String noticeNo = "R26QTS" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunityId, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		UUID revision = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version, structure_version,
			    input_hash, canonical_hash, canonical_payload, input_source_refs_json, input_components_json, quality_state_json, overall_status,
			    current_transition_seq, history_completeness, revision_status)
			VALUES (?, ?, 1, '테스트', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb, '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb, ?::jsonb, ?, 1, 'UNKNOWN', 'DRAFT')
			""", revision, opportunityId, "in-" + revision, "cn-" + revision,
			jsonMapper.writeValueAsString(quality.stateJson()), quality.overallStatus());
		return revision;
	}
}
