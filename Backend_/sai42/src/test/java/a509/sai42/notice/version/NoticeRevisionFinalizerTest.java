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
import a509.sai42.notice.version.NoticeRevisionFinalizer.Finalized;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftOutcome;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * DRAFT→FINALIZED 전이와 139 두 basis 행 기록의 원자성·재시도 멱등·payload 불변을 실제 DB로 검증한다
 * (BE3 회신 2026-11-04). 신청 단위 A안(2026-11-05)부터 139는 부모가 아니라 단위 버전 기준이다.
 * 최종화 <b>조건</b>은 검증 대상이 아니며, 여기서는 전이 단위만 직접 부른다.
 */
@IntegrationTest
class NoticeRevisionFinalizerTest {

	private static final Instant T = Instant.parse("2026-11-04T09:00:00Z");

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
	void DRAFT_생성에는_139가_없고_최종화_트랜잭션에서_FINALIZED와_단위_버전_139_두_행이_함께_생긴다() {
		DraftOutcome draft = newDraft();
		assertThat(outboxCount(draft.revisionId())).isZero();

		Finalized finalized = tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T));

		assertThat(finalized.alreadyFinalized()).isFalse();
		assertThat(finalized.revisionNo()).isEqualTo(1L);
		assertThat(finalized.units()).hasSize(1);
		assertThat(finalized.units().getFirst().outbox().created()).isTrue();
		assertThat(finalized.outboxRegistered()).isTrue();
		// 신청 단위 A안: 139는 부모가 아니라 단위 버전 기준
		assertThat(outboxCount(draft.revisionId())).isZero();
		UUID unitRevision = finalized.units().getFirst().revisionId();
		Map<String, Object> revision = jdbc.queryForMap(
			"SELECT revision_status, finalized_at FROM opportunity_revision WHERE id = ?", draft.revisionId());
		assertThat(revision.get("revision_status")).isEqualTo("FINALIZED");
		assertThat(((Timestamp) revision.get("finalized_at")).toInstant()).isEqualTo(T);

		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT id, data_basis, trigger_type, change_type, source_notice_version_no, occurred_at, payload_json
			FROM notice_outbox_events WHERE aggregate_id = ? ORDER BY data_basis
			""", unitRevision);
		assertThat(rows).extracting(row -> row.get("data_basis")).containsExactly("COMPANY_SHARED", "PUBLIC_ONLY");
		assertThat(rows).allSatisfy(row -> {
			assertThat(row.get("trigger_type")).isEqualTo("NOTICE_VERSION_CREATED");
			assertThat(row.get("change_type")).isEqualTo("ADDED");
			assertThat(row.get("source_notice_version_no")).isEqualTo(1L);
			assertThat(((Timestamp) row.get("occurred_at")).toInstant()).isEqualTo(T);
			Map<String, Object> payload = json(row.get("payload_json"));
			@SuppressWarnings("unchecked")
			Map<String, Object> sourceVersions = (Map<String, Object>) payload.get("sourceVersions");
			assertThat(sourceVersions.get("noticeVersionId")).isEqualTo(unitRevision.toString());
			assertThat(((Number) sourceVersions.get("noticeVersionNo")).longValue()).isEqualTo(1L);
		});
		assertThat(rows).extracting(row -> row.get("id"))
			.containsExactlyInAnyOrder(finalized.units().getFirst().outbox().publicOnlyDispatchId(),
				finalized.units().getFirst().outbox().companySharedDispatchId());
	}

	@Test
	void 최종화를_다시_시도해도_단위와_139를_새로_만들지_않고_id_payload_occurred_at_finalized_at이_그대로다() {
		DraftOutcome draft = newDraft();
		Finalized first = tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T));
		UUID unitRevision = first.units().getFirst().revisionId();
		List<Map<String, Object>> before = outboxRows(unitRevision);

		Finalized retried = tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), T.plusSeconds(3600)));

		assertThat(retried.alreadyFinalized()).isTrue();
		assertThat(retried.finalizedAt()).isEqualTo(T);
		assertThat(retried.units().getFirst().created()).isFalse();
		assertThat(retried.units().getFirst().revisionId()).isEqualTo(unitRevision);
		assertThat(retried.units().getFirst().outbox().created()).isFalse();
		assertThat(retried.units().getFirst().outbox().publicOnlyDispatchId())
			.isEqualTo(first.units().getFirst().outbox().publicOnlyDispatchId());
		assertThat(outboxRows(unitRevision)).isEqualTo(before);
		assertThat(jdbc.queryForObject("SELECT finalized_at FROM opportunity_revision WHERE id = ?", Timestamp.class,
			draft.revisionId()).toInstant()).isEqualTo(T);
	}

	@Test
	void 최종화_뒤_같은_트랜잭션이_실패하면_DRAFT로_남고_단위와_139도_남지_않는다() {
		DraftOutcome draft = newDraft();

		assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
			finalizer.finalizeDraft(draft.revisionId(), T);
			throw new IllegalStateException("후속 단계 실패");
		})).isInstanceOf(IllegalStateException.class);

		assertDraftWithoutOutbox(draft.revisionId());
		assertThat(units(draft.revisionId())).isZero();
	}

	@Test
	void 호출자_트랜잭션이_없어도_프록시가_연_한_트랜잭션에서_FINALIZED와_139_두_행이_함께_커밋된다() {
		DraftOutcome draft = newDraft();

		Finalized finalized = finalizer.finalizeDraft(draft.revisionId(), T);

		assertThat(finalized.outboxRegistered()).isTrue();
		assertThat(jdbc.queryForObject("SELECT revision_status FROM opportunity_revision WHERE id = ?", String.class,
			draft.revisionId())).isEqualTo("FINALIZED");
		assertThat(outboxCount(finalized.units().getFirst().revisionId())).isEqualTo(2);
	}

	@Test
	void 같은_버전을_동시에_최종화해도_전이는_한_번이고_단위는_하나_139는_두_행뿐이다() throws Exception {
		DraftOutcome draft = newDraft();
		int workers = 4;
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(workers);
		try {
			List<Future<Finalized>> futures = new ArrayList<>();
			for (int i = 0; i < workers; i++) {
				Instant at = T.plusSeconds(i);
				Callable<Finalized> task = () -> {
					start.await();
					return tx.execute(status -> finalizer.finalizeDraft(draft.revisionId(), at));
				};
				futures.add(pool.submit(task));
			}
			start.countDown();
			List<Finalized> results = new ArrayList<>();
			for (Future<Finalized> future : futures) {
				results.add(future.get(60, TimeUnit.SECONDS));
			}

			assertThat(results).filteredOn(result -> !result.alreadyFinalized()).hasSize(1);
			assertThat(results).extracting(Finalized::finalizedAt).containsOnly(results.stream()
				.filter(result -> !result.alreadyFinalized()).findFirst().orElseThrow().finalizedAt());
			assertThat(results).allMatch(Finalized::outboxRegistered);
			assertThat(units(draft.revisionId())).isEqualTo(1);
			assertThat(outboxCount(results.getFirst().units().getFirst().revisionId())).isEqualTo(2);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void 없는_버전은_최종화하지_않는다() {
		assertThatThrownBy(() -> tx.execute(status -> finalizer.finalizeDraft(IdGenerator.newId(), T)))
			.isInstanceOf(IllegalArgumentException.class);
	}

	private DraftOutcome newDraft() {
		UUID opportunityId = NoticeRevisionIdempotencyTest.opportunity(jdbc);
		return tx.execute(status -> writer.createDraftIfAbsent(
			NoticeRevisionIdempotencyTest.draft(opportunityId, "000", "fin-" + UUID.randomUUID())));
	}

	private int units(UUID parentRevisionId) {
		return jdbc.queryForObject("SELECT count(*) FROM opportunity_revision WHERE parent_opportunity_revision_id = ?",
			Integer.class, parentRevisionId);
	}

	private void assertDraftWithoutOutbox(UUID revisionId) {
		Map<String, Object> revision = jdbc.queryForMap(
			"SELECT revision_status, finalized_at FROM opportunity_revision WHERE id = ?", revisionId);
		assertThat(revision.get("revision_status")).isEqualTo("DRAFT");
		assertThat(revision.get("finalized_at")).isNull();
		assertThat(outboxCount(revisionId)).isZero();
	}

	private int outboxCount(UUID revisionId) {
		return jdbc.queryForObject("SELECT count(*) FROM notice_outbox_events WHERE aggregate_id = ?", Integer.class,
			revisionId);
	}

	private List<Map<String, Object>> outboxRows(UUID revisionId) {
		return jdbc.queryForList("""
			SELECT id, data_basis, occurred_at, payload_json::text AS payload FROM notice_outbox_events
			WHERE aggregate_id = ? ORDER BY data_basis
			""", revisionId);
	}

	@SuppressWarnings("unchecked")
	private Map<String, Object> json(Object pgObject) {
		return jsonMapper.readValue(pgObject.toString(), Map.class);
	}
}
