package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftOutcome;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftRevision;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 같은 입력의 재수집 멱등({@link NoticeRevisionWriter#createDraftIfAbsent}, 정기 수집)과 명시적 재정규화
 * ({@link NoticeRevisionWriter#createRenormalizedDraftIfAbsent})를 실제 DB로 검증한다. DRAFT 생성에서는 139가 0행이고
 * 139 두 행은 최종화 때만 생긴다. input_hash·structure_version·canonical 값은 테스트 전용 문자열이며 계산 규칙을 뜻하지 않는다.
 */
@IntegrationTest
class NoticeRevisionIdempotencyTest {

	private static final Instant T = Instant.parse("2026-11-03T18:00:00Z");

	@Autowired
	NoticeRevisionWriter writer;

	@Autowired
	NoticeRevisionFinalizer finalizer;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 초기_수집_품질은_RUNNING이고_003과_015_seq1이_같은_값이다() {
		UUID opportunityId = opportunity();

		DraftOutcome outcome = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "in-1")));

		assertThat(outcome.created()).isTrue();
		assertCounts(opportunityId, 1, 1, 0);
		QualityState initial = QualityState.initialCollecting();
		assertThat(initial).isEqualTo(new QualityState("NOT_READY", "RUNNING", "NOT_STARTED", "NOT_STARTED",
			"UNREVIEWED"));
		Map<String, Object> revision = jdbc.queryForMap(
			"SELECT overall_status, quality_state_json, current_transition_seq FROM opportunity_revision WHERE id = ?",
			outcome.revisionId());
		assertThat(revision.get("overall_status")).isEqualTo("NOT_READY");
		assertThat(json(revision.get("quality_state_json"))).isEqualTo(initial.stateJson());
		assertThat(revision.get("current_transition_seq")).isEqualTo(1L);
		Map<String, Object> transition = jdbc.queryForMap(
			"SELECT transition_seq, next_quality_json FROM processing_run WHERE id = ?", outcome.transitionRunId());
		assertThat(transition.get("transition_seq")).isEqualTo(1L);
		assertThat(json(transition.get("next_quality_json"))).isEqualTo(initial.envelope());
	}

	@Test
	void 같은_입력을_다시_수집하면_003_015를_새로_만들지_않고_기존_버전을_돌려준다() {
		UUID opportunityId = opportunity();
		DraftOutcome first = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "same")));

		DraftOutcome again = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "same")));

		assertThat(again.created()).isFalse();
		assertThat(again.revisionId()).isEqualTo(first.revisionId());
		assertThat(again.revisionNo()).isEqualTo(1L);
		assertThat(again.revisionStatus()).isEqualTo("DRAFT");
		assertThat(again.transitionRunId()).isNull();
		assertCounts(opportunityId, 1, 1, 0);
	}

	@Test
	void 같은_공고라도_입력이_바뀌면_새_버전을_만들고_revision_no를_올린다() {
		UUID opportunityId = opportunity();
		tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "in-1")));

		DraftOutcome changed = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "in-2")));
		DraftOutcome nextOrder = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "001", "in-2")));

		assertThat(changed.created()).isTrue();
		assertThat(changed.revisionNo()).isEqualTo(2L);
		assertThat(nextOrder.created()).isTrue();
		assertThat(nextOrder.revisionNo()).isEqualTo(3L);
		assertCounts(opportunityId, 3, 3, 0);
	}

	@Test
	void 확정된_버전과_같은_입력을_다시_만나도_새로_만들지_않고_확정_상태를_그대로_돌려준다() {
		UUID opportunityId = opportunity();
		DraftOutcome first = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "same")));
		tx.execute(status -> finalizer.finalizeDraft(first.revisionId(), T));

		DraftOutcome again = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "same")));

		assertThat(again.created()).isFalse();
		assertThat(again.revisionStatus()).isEqualTo("FINALIZED");
		assertCounts(opportunityId, 1, 1, 2);
	}

	@Test
	void 같은_입력을_동시에_수집해도_버전은_하나만_생기고_어느_쪽도_실패하지_않는다() throws Exception {
		UUID opportunityId = opportunity();
		int workers = 4;
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(workers);
		try {
			List<Future<DraftOutcome>> futures = new ArrayList<>();
			for (int i = 0; i < workers; i++) {
				Callable<DraftOutcome> task = () -> {
					start.await();
					return tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "same")));
				};
				futures.add(pool.submit(task));
			}
			start.countDown();
			List<DraftOutcome> outcomes = new ArrayList<>();
			for (Future<DraftOutcome> future : futures) {
				outcomes.add(future.get(60, TimeUnit.SECONDS));
			}

			assertThat(outcomes).filteredOn(DraftOutcome::created).hasSize(1);
			assertThat(outcomes).extracting(DraftOutcome::revisionId).containsOnly(outcomes.getFirst().revisionId());
			assertCounts(opportunityId, 1, 1, 0);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void 생성_뒤_페이지_트랜잭션이_실패하면_003_015가_모두_남지_않고_다시_수집하면_새로_만든다() {
		UUID opportunityId = opportunity();

		assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
			writer.createDraftIfAbsent(draft(opportunityId, "000", "same"));
			throw new IllegalStateException("페이지 커밋 실패");
		})).isInstanceOf(IllegalStateException.class);
		assertCounts(opportunityId, 0, 0, 0);

		DraftOutcome retried = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "same")));
		assertThat(retried.created()).isTrue();
		assertThat(retried.revisionNo()).isEqualTo(1L);
		assertCounts(opportunityId, 1, 1, 0);
	}

	@Test
	void 정기_수집에서_구조_버전만_다르면_재관측이고_새_버전을_만들지_않는다() {
		UUID opportunityId = opportunity();
		DraftOutcome first = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "same", "s-v1")));
		tx.execute(status -> finalizer.finalizeDraft(first.revisionId(), T));

		DraftOutcome again = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "same", "s-v2")));

		assertThat(again.created()).isFalse();
		assertThat(again.revisionId()).isEqualTo(first.revisionId());
		assertThat(jdbc.queryForObject("SELECT structure_version FROM opportunity_revision WHERE id = ?", String.class,
			first.revisionId())).isEqualTo("s-v1");
		assertCounts(opportunityId, 1, 1, 2);
	}

	@Test
	void 명시적_재정규화는_같은_입력_새_구조로_새_버전을_만들고_최종화_때_NOTICE_VERSION_CREATED_두_행을_기록한다() {
		UUID opportunityId = opportunity();
		DraftOutcome first = tx.execute(status -> writer.createDraftIfAbsent(draft(opportunityId, "000", "same", "s-v1")));
		tx.execute(status -> finalizer.finalizeDraft(first.revisionId(), T));

		DraftOutcome renormalized = tx.execute(status -> writer.createRenormalizedDraftIfAbsent(
			draft(opportunityId, "000", "same", "s-v2")));
		DraftOutcome repeated = tx.execute(status -> writer.createRenormalizedDraftIfAbsent(
			draft(opportunityId, "000", "same", "s-v2")));

		assertThat(renormalized.created()).isTrue();
		assertThat(renormalized.revisionNo()).isEqualTo(2L);
		assertThat(repeated.created()).isFalse();
		assertThat(repeated.revisionId()).isEqualTo(renormalized.revisionId());
		assertCounts(opportunityId, 2, 2, 2); // 재정규화 DRAFT 동안 139는 기존 버전 두 행뿐
		assertThat(jdbc.queryForObject("SELECT revision_status FROM opportunity_revision WHERE id = ?", String.class,
			first.revisionId())).isEqualTo("FINALIZED");

		tx.execute(status -> finalizer.finalizeDraft(renormalized.revisionId(), T.plusSeconds(60)));

		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT trigger_type, change_type, source_notice_version_no FROM notice_outbox_events
			WHERE aggregate_id IN (SELECT id FROM opportunity_revision WHERE parent_opportunity_revision_id = ?)
			ORDER BY data_basis
			""", renormalized.revisionId());
		assertThat(rows).hasSize(2).allSatisfy(row -> {
			assertThat(row.get("trigger_type")).isEqualTo("NOTICE_VERSION_CREATED");
			assertThat(row.get("change_type")).isEqualTo("ADDED");
			assertThat(row.get("source_notice_version_no")).isEqualTo(2L);
		});
		assertCounts(opportunityId, 2, 2, 4);
	}

	@Test
	void 같은_입력의_기존_버전이_없으면_재정규화를_거절한다() {
		UUID opportunityId = opportunity();

		assertThatThrownBy(() -> tx.execute(status -> writer.createRenormalizedDraftIfAbsent(
			draft(opportunityId, "000", "never", "s-v2")))).isInstanceOf(IllegalArgumentException.class);
		assertCounts(opportunityId, 0, 0, 0);
	}

	private void assertCounts(UUID opportunityId, int revisions, int transitions, int outboxRows) {
		assertThat(jdbc.queryForObject("SELECT count(*) FROM opportunity_revision WHERE opportunity_id = ?",
			Integer.class, opportunityId)).as("003").isEqualTo(revisions);
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM processing_run r JOIN opportunity_revision v ON v.id = r.opportunity_revision_id
			WHERE v.opportunity_id = ?
			""", Integer.class, opportunityId)).as("015").isEqualTo(transitions);
		// 신청 단위 A안: 139는 이 공고 버전에 달린 단위 버전 기준
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM notice_outbox_events WHERE aggregate_id IN (
			    SELECT c.id FROM opportunity_revision c JOIN opportunity_revision p ON p.id = c.parent_opportunity_revision_id
			    WHERE p.opportunity_id = ?)
			""", Integer.class, opportunityId)).as("139").isEqualTo(outboxRows);
	}

	static DraftRevision draft(UUID opportunityId, String order, String inputHash) {
		return draft(opportunityId, order, inputHash, "test");
	}

	static DraftRevision draft(UUID opportunityId, String order, String inputHash, String structureVersion) {
		return new DraftRevision(opportunityId, order, null, "용역", "테스트 공고 " + inputHash, T, testInput(inputHash),
			structureVersion, "cn-" + inputHash + "-" + structureVersion, Map.of("title", "테스트 공고"), List.of(),
			QualityState.initialCollecting(), T);
	}

	/**
	 * 테스트 전용 입력 구성(schema "test"). 목록 항목 원문 해시 자리에 표지 문자열의 SHA-256을 넣어, 같은 표지면 같은 input_hash가
	 * 되게 한다(운영 원문 해시 아님).
	 */
	static NoticeInputComponents testInput(String label) {
		return NoticeInputComponents.listItemOnly("test", NoticeCanonicalJson.sha256Hex(label));
	}

	static UUID opportunity(JdbcTemplate jdbc) {
		UUID id = IdGenerator.newId();
		String noticeNo = "R26FIN" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		return id;
	}

	private UUID opportunity() {
		UUID id = IdGenerator.newId();
		String noticeNo = "R26IDM" + UUID.randomUUID().toString().substring(0, 8);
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
