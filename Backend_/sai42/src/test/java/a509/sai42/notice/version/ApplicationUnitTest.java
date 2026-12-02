package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.outbox.ChangedNoticeResolver;
import a509.sai42.notice.outbox.ChangedNoticeResolver.ChangedResource;
import a509.sai42.notice.outbox.ChangedNoticeResolver.SourceVersions;
import a509.sai42.notice.outbox.ChangedNoticeResolver.UnitTarget;
import a509.sai42.notice.quality.ChildQualityTransitionMirror;
import a509.sai42.notice.quality.NoticeQualityPolicy;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.version.NoticeRevisionFinalizer.Finalized;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftOutcome;
import a509.sai42.support.IntegrationTest;

/**
 * 신청 단위 A안(BE3 11-05 조건부 확정)을 실제 DB로 확인한다: 단위 키(분류 번호·DEFAULT), 단위 002·003·004 생성, 품질 값 복사,
 * 기존 FINALIZED 백필(139 없음), 어댑터의 부모 → 단위 매핑.
 */
@IntegrationTest
class ApplicationUnitTest {

	private static final Instant T = Instant.parse("2026-11-05T09:00:00Z");

	@Autowired
	NoticeRevisionWriter writer;

	@Autowired
	NoticeRevisionFinalizer finalizer;

	@Autowired
	ApplicationUnitBackfillRunner backfill;

	@Autowired
	QualityTransitionService transitions;

	@Autowired
	ChangedNoticeResolver resolver;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 분류_번호가_있으면_분류마다_단위를_만들고_004와_부모_버전_연결을_남긴다() {
		DraftOutcome draft = newDraft();
		baseAmount(draft.revisionId(), "2");
		baseAmount(draft.revisionId(), "1");
		baseAmount(draft.revisionId(), "1"); // 같은 분류가 여러 행이어도 단위는 하나

		Finalized finalized = tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T));

		assertThat(finalized.units()).extracting(ApplicationUnitWriter.Unit::unitKey).containsExactly("CLS:1", "CLS:2");
		for (ApplicationUnitWriter.Unit unit : finalized.units()) {
			Map<String, Object> rev = jdbc.queryForMap("""
				SELECT r.revision_status, r.parent_opportunity_revision_id, r.overall_status, r.notice_title, o.unit_type,
				       o.source_unit_key, o.source_record_key
				FROM opportunity_revision r JOIN opportunity o ON o.id = r.opportunity_id WHERE r.id = ?
				""", unit.revisionId());
			assertThat(rev).containsEntry("revision_status", "FINALIZED").containsEntry("unit_type", "APPLICATION_UNIT")
				.containsEntry("parent_opportunity_revision_id", draft.revisionId()).containsEntry("source_unit_key", unit.unitKey());
			assertThat(rev.get("notice_title")).isEqualTo(jdbc.queryForObject(
				"SELECT notice_title FROM opportunity_revision WHERE id = ?", String.class, draft.revisionId()));
		}
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM opportunity_relation WHERE opportunity_revision_id = ? AND relation_type = 'HAS_APPLICATION_UNIT'
			""", Integer.class, draft.revisionId())).isEqualTo(2);
	}

	@Test
	void 분류_번호가_없으면_DEFAULT_단위_하나다() {
		DraftOutcome draft = newDraft();
		Finalized finalized = tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T));
		assertThat(finalized.units()).extracting(ApplicationUnitWriter.Unit::unitKey)
			.containsExactly(ApplicationUnitWriter.DEFAULT_UNIT_KEY);
	}

	@Test
	void 단위_생성때_부모_015_이력을_복사하고_부모_전이마다_같은_seq_같은_봉투로_자식에_미러링한다() {
		DraftOutcome draft = newDraft();
		baseAmount(draft.revisionId(), "1");
		baseAmount(draft.revisionId(), "2");
		Finalized finalized = tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T));
		List<UUID> units = finalized.units().stream().map(ApplicationUnitWriter.Unit::revisionId).toList();
		// 생성 직후: 자식 seq = 부모 seq, 자식 015 = 부모 015 이력 전체
		for (UUID unit : units) {
			assertMirrored(draft.revisionId(), unit);
		}

		QualityState current = transitions.current(draft.revisionId());
		QualityState next = NoticeQualityPolicy.withStages("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", current.reviewStatus());
		QualityTransitionService.Transition parentTransition = tx.execute(status -> transitions.transition(
			draft.revisionId(), next, "test:" + UUID.randomUUID(),
			new QualityTransitionService.Actor(QualityTransitionService.Actor.Type.SYSTEM, "test"),
			new QualityTransitionService.Reason("TEST", "자식 복사"), NoticeQualityPolicy.VERSION, T));

		for (UUID unit : units) {
			assertMirrored(draft.revisionId(), unit);
			Map<String, Object> mirror = jdbc.queryForMap("""
				SELECT actor_type, actor_ref, reason_code, input_refs_json -> 0 ->> 'type' AS ref_type,
				       input_refs_json -> 0 ->> 'id' AS ref_id
				FROM processing_run WHERE opportunity_revision_id = ? AND transition_seq = ?
				""", unit, parentTransition.seq());
			assertThat(mirror).containsEntry("actor_type", "SYSTEM")
				.containsEntry("actor_ref", ChildQualityTransitionMirror.ACTOR_REF)
				.containsEntry("reason_code", ChildQualityTransitionMirror.REASON_CODE)
				.containsEntry("ref_type", ChildQualityTransitionMirror.PARENT_REF_TYPE)
				.containsEntry("ref_id", parentTransition.runId().toString());
		}

		// 같은 멱등 키 재요청은 부모·자식 모두 새 행을 만들지 않는다
		int before = jdbc.queryForObject("SELECT count(*) FROM processing_run WHERE opportunity_revision_id = ?",
			Integer.class, units.getFirst());
		String key = jdbc.queryForObject("SELECT idempotency_key FROM processing_run WHERE id = ?", String.class,
			parentTransition.runId());
		tx.execute(status -> transitions.transition(draft.revisionId(), next, key,
			new QualityTransitionService.Actor(QualityTransitionService.Actor.Type.SYSTEM, "test"),
			new QualityTransitionService.Reason("TEST", "재요청"), NoticeQualityPolicy.VERSION, T));
		assertThat(jdbc.queryForObject("SELECT count(*) FROM processing_run WHERE opportunity_revision_id = ?",
			Integer.class, units.getFirst())).isEqualTo(before);
	}

	@Autowired
	a509.sai42.notice.structuring.NoticeResultSetStore resultSets;

	@Autowired
	a509.sai42.notice.structuring.NoticeAdoptionService adoption;

	@Test
	void 부모가_READY에_도달하면_채택이_있을_때만_단위마다_두_basis_READY_이벤트를_남기고_재요청은_새_행이_없다() {
		DraftOutcome draft = newDraft();
		baseAmount(draft.revisionId(), "1");
		baseAmount(draft.revisionId(), "2");
		Finalized finalized = tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T));
		UUID parent = draft.revisionId();
		QualityState ready = NoticeQualityPolicy.withStages("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "APPROVED");
		QualityState down = NoticeQualityPolicy.withStages("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "UNREVIEWED");
		var actor = new QualityTransitionService.Actor(QualityTransitionService.Actor.Type.SYSTEM, "test");
		var reason = new QualityTransitionService.Reason("TEST", "READY");
		String readyCount = """
			SELECT count(*) FROM notice_outbox_events WHERE trigger_type = 'NOTICE_VERSION_READY'
			  AND opportunity_id IN (SELECT opportunity_id FROM opportunity_revision WHERE parent_opportunity_revision_id = ?)
			""";

		// 채택 없음: READY여도 이벤트 없음
		tx.execute(status -> transitions.transition(parent, ready, "r1", actor, reason, NoticeQualityPolicy.VERSION, T));
		assertThat(jdbc.queryForObject(readyCount, Integer.class, parent)).isZero();

		// 채택 뒤 하향 → 다시 READY: 단위 2개 × basis 2 = 4행, payload ready 묶음
		UUID bundle = adopt(parent);
		tx.execute(status -> transitions.transition(parent, down, "d1", actor, reason, NoticeQualityPolicy.VERSION, T));
		QualityTransitionService.Transition again = tx.execute(status -> transitions.transition(parent, ready, "r2", actor,
			reason, NoticeQualityPolicy.VERSION, T.plusSeconds(10)));
		assertThat(jdbc.queryForObject(readyCount, Integer.class, parent)).isEqualTo(finalized.units().size() * 2);
		Map<String, Object> row = jdbc.queryForMap("""
			SELECT source_transition_id, source_transition_seq, payload_json ->> 'trigger' AS trigger,
			       payload_json -> 'ready' ->> 'eventId' AS event_id, payload_json -> 'ready' -> 'bundle' ->> 'bundleId' AS b,
			       payload_json -> 'ready' -> 'bundle' ->> 'pointerSeq' AS p, payload_json ->> 'changeType' AS change_type
			FROM notice_outbox_events WHERE trigger_type = 'NOTICE_VERSION_READY' AND aggregate_id = ? AND data_basis = 'PUBLIC_ONLY'
			""", finalized.units().getFirst().revisionId());
		assertThat(row).containsEntry("source_transition_id", again.runId())
			.containsEntry("source_transition_seq", again.seq()).containsEntry("trigger", "NOTICE_VERSION_READY")
			.containsEntry("event_id", again.runId().toString()).containsEntry("b", bundle.toString())
			.containsEntry("p", "1").containsEntry("change_type", "MODIFIED");

		// 같은 멱등 키 재요청·READY 유지 전이는 새 행 없음
		tx.execute(status -> transitions.transition(parent, ready, "r2", actor, reason, NoticeQualityPolicy.VERSION, T));
		assertThat(jdbc.queryForObject(readyCount, Integer.class, parent)).isEqualTo(finalized.units().size() * 2);
	}

	@Autowired
	a509.sai42.reanalysis.api.NoticeReadyStateSource readyState;

	@Test
	void 채택_변경은_부모가_READY일_때만_단위마다_두_basis_이벤트를_남기고_BE3_포트가_현재_전이와_채택을_판정한다() {
		DraftOutcome draft = newDraft();
		baseAmount(draft.revisionId(), "1");
		Finalized finalized = tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T));
		UUID parent = draft.revisionId();
		UUID unitRevision = finalized.units().getFirst().revisionId();
		var actor = new QualityTransitionService.Actor(QualityTransitionService.Actor.Type.SYSTEM, "test");
		var reason = new QualityTransitionService.Reason("TEST", "채택");
		String changedCount = """
			SELECT count(*) FROM notice_outbox_events WHERE trigger_type = 'NOTICE_ANALYSIS_INPUT_CHANGED' AND aggregate_id = ?
			""";

		UUID first = adopt(parent); // READY 아님 → 채택 변경 이벤트 없음
		assertThat(jdbc.queryForObject(changedCount, Integer.class, unitRevision)).isZero();
		QualityTransitionService.Transition ready = tx.execute(status -> transitions.transition(parent,
			NoticeQualityPolicy.withStages("SUCCEEDED", "SUCCEEDED", "SUCCEEDED", "APPROVED"), "ra", actor, reason,
			NoticeQualityPolicy.VERSION, T));
		UUID second = adopt(parent); // READY에서 다른 묶음 → pointerSeq 2, 단위마다 두 basis

		assertThat(jdbc.queryForObject(changedCount, Integer.class, unitRevision)).isEqualTo(2);
		assertThat(jdbc.queryForObject("""
			SELECT source_pointer_seq FROM notice_outbox_events
			WHERE trigger_type = 'NOTICE_ANALYSIS_INPUT_CHANGED' AND aggregate_id = ? AND data_basis = 'PUBLIC_ONLY'
			""", Long.class, unitRevision)).isEqualTo(2L);

		var current = readyState.currentTransition(unitRevision).orElseThrow();
		assertThat(current.parentNoticeVersionId()).isEqualTo(parent);
		assertThat(current.overallStatus()).isEqualTo("READY");
		assertThat(current.transitionId()).isEqualTo(ready.runId());
		assertThat(current.transitionSeq()).isEqualTo(ready.seq());
		assertThat(readyState.checkAdoption(unitRevision, 2, second)).isEqualTo("MATCHES");
		assertThat(readyState.checkAdoption(unitRevision, 1, first)).isEqualTo("POINTER_ADVANCED");
		assertThat(readyState.checkAdoption(unitRevision, 2, first)).isEqualTo("MISMATCH");
	}

	private UUID adopt(UUID revision) {
		var spec = new a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec("BE2_NORMALIZER", "t", "t", Map.of(),
			null, null);
		UUID set = resultSets.open(revision, null, spec, List.of(new a509.sai42.notice.structuring.NoticeResultSetStore
			.Input("BODY", "BODY", null, null, null, "fp", Map.of())));
		resultSets.storeItems(set, List.of(new a509.sai42.notice.structuring.NoticeResultSetStore.Outcome("BODY",
			"PROCESSED", true, Map.of())), List.of(new a509.sai42.notice.structuring.NoticeResultSetStore.Area("TASK",
			"SUCCEEDED", 0)), List.of());
		resultSets.seal(set, "c-" + set);
		UUID s1 = adoption.inputSelection(revision, "select/v1", 1, List.of(new a509.sai42.notice.structuring
			.NoticeAdoptionService.InputItem("BODY", "BODY", "fp", "REQUIRED", List.of("TASK"), null, null)));
		UUID s2 = adoption.reviewSnapshot(revision, s1, "agg/v1", true, 0, List.of(new a509.sai42.notice.structuring
			.NoticeAdoptionService.InputAdoption("BODY", set, List.of("TASK"))), List.of(), Map.of());
		UUID bundle = adoption.bundle(revision, s2, null, null, "NO_CORE_TASKS");
		adoption.adopt(revision, bundle, "SYSTEM", "test", "TEST", T);
		return bundle;
	}

	/** 자식 현재 품질·seq = 부모, 자식 015(seq·이전/다음 봉투·정책·시각) = 부모 015. */
	private void assertMirrored(UUID parent, UUID child) {
		Map<String, Object> p = jdbc.queryForMap("""
			SELECT overall_status, quality_state_json::text AS q, current_transition_seq FROM opportunity_revision WHERE id = ?
			""", parent);
		Map<String, Object> c = jdbc.queryForMap("""
			SELECT overall_status, quality_state_json::text AS q, current_transition_seq FROM opportunity_revision WHERE id = ?
			""", child);
		assertThat(c).isEqualTo(p);
		String history = """
			SELECT transition_seq, previous_quality_json::text, next_quality_json::text, policy_version, occurred_at
			FROM processing_run WHERE opportunity_revision_id = ? AND event_type = 'QUALITY_TRANSITION' ORDER BY transition_seq
			""";
		assertThat(jdbc.queryForList(history, child)).isEqualTo(jdbc.queryForList(history, parent)).isNotEmpty();
	}

	@Test
	void 백필은_단위_키를_확정할_수_있는_기존_FINALIZED에만_단위를_만들고_139는_새로_내지_않는다() {
		UUID empty = finalizedWithoutUnits("EMPTY");
		UUID unknown = finalizedWithoutUnits("COLLECTED");
		UUID withRows = finalizedWithoutUnits("COLLECTED");
		baseAmount(withRows, "7");

		ApplicationUnitBackfillRunner.Summary summary = backfill.runOnce(1000);

		assertThat(summary.skipped()).isGreaterThanOrEqualTo(1);
		assertThat(unitKeys(empty)).containsExactly("DEFAULT");
		assertThat(unitKeys(withRows)).containsExactly("CLS:7");
		assertThat(unitKeys(unknown)).isEmpty();
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM notice_outbox_events WHERE aggregate_id IN (
			    SELECT id FROM opportunity_revision WHERE parent_opportunity_revision_id IN (?, ?))
			""", Integer.class, empty, withRows)).isZero();
		// 백필로 만든 단위도 부모 015 이력을 복사한다
		assertMirrored(empty, jdbc.queryForObject(
			"SELECT id FROM opportunity_revision WHERE parent_opportunity_revision_id = ?", UUID.class, empty));
		// 다시 돌려도 늘지 않는다
		backfill.runOnce(1000);
		assertThat(unitKeys(empty)).hasSize(1);
	}

	@Test
	void 어댑터는_부모_버전을_단위_버전_목록으로_단위_버전은_그대로_돌려준다() {
		DraftOutcome draft = newDraft();
		baseAmount(draft.revisionId(), "1");
		baseAmount(draft.revisionId(), "2");
		Finalized finalized = tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T));

		List<UnitTarget> fromParent = resolver.targetUnits(
			new ChangedResource("NOTICE_VERSION", draft.revisionId(), 1L), new SourceVersions(draft.revisionId(), 1L));
		assertThat(fromParent).extracting(UnitTarget::unitRevisionId)
			.containsExactlyElementsOf(finalized.units().stream().map(ApplicationUnitWriter.Unit::revisionId).toList());

		ApplicationUnitWriter.Unit unit = finalized.units().getFirst();
		List<UnitTarget> fromUnit = resolver.targetUnits(new ChangedResource("NOTICE_VERSION", unit.revisionId(),
			unit.revisionNo()), new SourceVersions(unit.revisionId(), unit.revisionNo()));
		assertThat(fromUnit).containsExactly(new UnitTarget(unit.unitId(), unit.revisionId(), unit.revisionNo()));
	}

	@Test
	void 확정_공고_버전에_신청_단위가_아직_없으면_빈_목록이_아니라_미준비다() {
		// A안 이전에 확정되고 백필 전인 공고 버전(운영 46행의 원인 003과 같은 상태)
		DraftOutcome draft = newDraft();
		jdbc.update("UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = now() WHERE id = ?",
			draft.revisionId());

		assertThatThrownBy(() -> resolver.targetUnits(new ChangedResource("NOTICE_VERSION", draft.revisionId(), 1L),
			new SourceVersions(draft.revisionId(), 1L)))
			.isInstanceOf(a509.sai42.notice.outbox.ChangedNoticeResolver.ApplicationUnitsNotReadyException.class)
			.cause().isInstanceOfSatisfying(a509.sai42.common.outbox.OutboxNotReadyException.class,
				e -> assertThat(e.reason()).isEqualTo(a509.sai42.common.outbox.OutboxNotReadyException.Reason.NOTICE_NOT_FINALIZED));
	}

	// ---- 도우미 ----

	private DraftOutcome newDraft() {
		UUID opportunityId = NoticeRevisionIdempotencyTest.opportunity(jdbc);
		return tx.execute(status -> writer.createDraftIfAbsent(
			NoticeRevisionIdempotencyTest.draft(opportunityId, "000", "unit-" + UUID.randomUUID())));
	}

	/** A안 이전처럼 단위 없이 FINALIZED된 공고 버전(기초금액 조회 상태 지정). */
	private UUID finalizedWithoutUnits(String basisStatus) {
		UUID revision = newDraft().revisionId();
		jdbc.update("""
			UPDATE opportunity_revision SET revision_status = 'FINALIZED', finalized_at = ?,
			    input_components_json = jsonb_set(input_components_json, '{components,basis_amount}',
			        jsonb_build_object('status', ?::text, 'content_sha256', ?::text))
			WHERE id = ?
			""", java.sql.Timestamp.from(T), basisStatus, "COLLECTED".equals(basisStatus) ? "a".repeat(64) : null,
			revision);
		return revision;
	}

	private void baseAmount(UUID revisionId, String classification) {
		jdbc.update("""
			INSERT INTO notice_base_amount (id, opportunity_revision_id, bid_classification_no, canonical_item_id)
			VALUES (?, ?, ?, ?)
			""", IdGenerator.newId(), revisionId, classification, "base/" + UUID.randomUUID());
	}

	private List<String> unitKeys(UUID parentRevisionId) {
		return jdbc.queryForList("""
			SELECT o.source_unit_key FROM opportunity_revision r JOIN opportunity o ON o.id = r.opportunity_id
			WHERE r.parent_opportunity_revision_id = ? ORDER BY 1
			""", String.class, parentRevisionId);
	}
}
