package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.version.NoticeRevisionFinalization.Candidate;
import a509.sai42.notice.version.NoticeRevisionFinalization.Superseded;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftRevision;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 최종화 주기 실행을 실제 DB로 확인한다. 테스트 DB는 다른 테스트의 DRAFT도 공유하므로 이 테스트가 만든 버전만 검사한다.
 */
@IntegrationTest
class NoticeFinalizationRunnerTest {

	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");
	private static final String LIST_OPERATION = "getBidPblancListInfoServc";
	private static final int ALL = 100_000;

	@Autowired
	NoticeFinalizationRunner runner;

	@Autowired
	NoticeRevisionFinalization finalization;

	@Autowired
	NoticeRevisionWriter writer;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	ApplicationContext context;

	@Test
	void 막힌_DRAFT가_앞에_있어도_페이지를_넘겨_뒤의_준비된_DRAFT를_봉인하고_막힌_것은_DRAFT로_둔다() {
		UUID stuck = draft(item(), false, NoticeRevisionIdempotencyTest.opportunity(jdbc));
		UUID ready = draft(item(), true, NoticeRevisionIdempotencyTest.opportunity(jdbc));

		NoticeFinalizationRunner.RunReport report = runner.runOnce(1, ALL);

		assertThat(status(ready)).isEqualTo("FINALIZED");
		assertThat(status(stuck)).isEqualTo("DRAFT");
		assertThat(report.finalized()).isGreaterThanOrEqualTo(1);
		assertThat(report.skipped().get(NoticeRevisionFinalization.SkipReason.INPUT_INCOMPLETE)).isGreaterThanOrEqualTo(1);
		assertThat(report.truncated()).isFalse();
		// 다시 돌려도 이미 봉인한 버전은 후보가 아니다
		assertThat(candidateIds()).doesNotContain(ready).contains(stuck);
	}

	@Test
	void 더_새_버전이_있는_옛_DRAFT는_후보에서_빠지고_최신_버전과_함께_조회된다() {
		UUID opportunityId = NoticeRevisionIdempotencyTest.opportunity(jdbc);
		Map<String, Object> raw = item();
		UUID older = draft(raw, true, opportunityId);
		Map<String, Object> corrected = new LinkedHashMap<>(raw);
		corrected.put("bidNtceNm", "정정 공고");
		UUID newer = draft(corrected, true, opportunityId);

		assertThat(candidateIds()).contains(newer).doesNotContain(older);
		assertThat(finalization.supersededDrafts(ALL)).filteredOn(s -> s.revisionId().equals(older))
			.singleElement().extracting(Superseded::latestRevisionId).isEqualTo(newer);

		runner.runOnce(100, ALL);

		assertThat(status(newer)).isEqualTo("FINALIZED");
		assertThat(status(older)).isEqualTo("DRAFT");
		assertThat(jdbc.queryForObject("SELECT current_transition_seq FROM opportunity_revision WHERE id = ?", Long.class,
			older)).isEqualTo(1L);
	}

	@Test
	void 기본_설정에서는_주기_실행_빈이_없다() {
		assertThat(context.getBeanNamesForType(NoticeFinalizationScheduler.class)).isEmpty();
	}

	// ---- 도우미 ----

	private List<UUID> candidateIds() {
		return finalization.candidates(null, ALL).stream().map(Candidate::revisionId).toList();
	}

	private String status(UUID revisionId) {
		return jdbc.queryForObject("SELECT revision_status FROM opportunity_revision WHERE id = ?", String.class, revisionId);
	}

	private static Map<String, Object> item() {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("bidNtceNo", "R26RN" + UUID.randomUUID().toString().substring(0, 8));
		item.put("bidNtceOrd", "000");
		item.put("bidNtceNm", "최종화 실행 테스트");
		return item;
	}

	private UUID draft(Map<String, Object> raw, boolean lookupsCollected, UUID opportunityId) {
		UUID apiCallId = IdGenerator.newId();
		String text = jsonMapper.writeValueAsString(Map.of("response", Map.of("body", Map.of("items", List.of(raw)))));
		jdbc.update("""
			INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
			                      mapping_version, policy_version, request_params_json, request_scope_json, requested_at,
			                      completed_at, call_status, total_count, returned_count, response_availability, response_text,
			                      response_hash, response_metadata_json)
			VALUES (?, 'G2B', 'BidPublicInfoService', ?, 'v1', 'v1', 'v1', 'v1', '{}'::jsonb, '{}'::jsonb, ?, ?,
			        'SUCCESS_WITH_DATA', 1, 1, 'AVAILABLE', ?, 'h', '{"hash_algorithm":"sha256"}'::jsonb)
			""", apiCallId, LIST_OPERATION, Timestamp.from(T), Timestamp.from(T), text);
		String listSha = NoticeInputComponents.listItemSha256(raw);
		NoticeInputComponents.Component empty = NoticeInputComponents.Component.of(NoticeInputComponents.Status.EMPTY);
		NoticeInputComponents components = lookupsCollected
			? NoticeInputComponents.of("test", listSha, empty, empty, empty)
			: NoticeInputComponents.listItemOnly("test", listSha);
		Map<String, Object> ref = new LinkedHashMap<>();
		ref.put("schema_version", 1);
		ref.put("api_call_id", apiCallId.toString());
		ref.put("record_locator", "/response/body/items/0");
		ref.put("source_field_path", "/bidNtceNo");
		ref.put("source_system", "G2B");
		ref.put("operation_name", LIST_OPERATION);
		ref.put("item_index", 0);
		DraftRevision draft = new DraftRevision(opportunityId, "000", null, "용역", (String) raw.get("bidNtceNm"), T,
			components, "test", "cn-" + UUID.randomUUID(), Map.of("title", "테스트"), List.of(ref),
			QualityState.initialCollecting(), T);
		return tx.execute(status -> writer.createDraftIfAbsent(draft)).revisionId();
	}
}
