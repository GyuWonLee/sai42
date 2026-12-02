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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.attachment.NoticeDocumentRegistrar;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.version.NoticeRevisionFinalization.Outcome;
import a509.sai42.notice.version.NoticeRevisionFinalization.SkipReason;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftRevision;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 최종화 처리 단위(DB-02 판단표 v2 F0~F7)를 실제 DB로 확인한다. 041 원문·003·006을 실제 쓰기 경로로 만든다.
 */
@IntegrationTest
class NoticeRevisionFinalizationTest {

	private static final Instant T = Instant.parse("2026-11-04T09:00:00Z");
	private static final String LIST_OPERATION = "getBidPblancListInfoServc";

	@Autowired
	NoticeRevisionFinalization finalization;

	@Autowired
	NoticeRevisionWriter writer;

	@Autowired
	NoticeDocumentRegistrar registrar;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 조건을_모두_만족하면_품질_전이와_FINALIZED와_139를_한_트랜잭션에_쓰고_첨부_0건이어도_추출은_비적용이_아니다() {
		Draft draft = draft(item(), true);

		Outcome outcome = finalization.finalizeIfReady(draft.revisionId());

		assertThat(outcome).isInstanceOf(Outcome.Finalized.class);
		var finalized = (Outcome.Finalized) outcome;
		assertThat(finalized.transitionSeq()).isEqualTo(2);
		assertThat(finalized.quality()).isEqualTo(new QualityState("NOT_READY", "SUCCEEDED", "NOT_STARTED", "NOT_STARTED",
			"UNREVIEWED"));
		assertThat(jdbc.queryForMap("SELECT revision_status, overall_status, current_transition_seq FROM opportunity_revision "
			+ "WHERE id = ?", draft.revisionId())).containsEntry("revision_status", "FINALIZED")
			.containsEntry("overall_status", "NOT_READY").containsEntry("current_transition_seq", 2L);
		assertThat(outbox(draft.revisionId())).isEqualTo(2);
		// 다시 불러도 아무것도 바꾸지 않는다
		assertThat(finalization.finalizeIfReady(draft.revisionId()))
			.isEqualTo(new Outcome.Skipped(draft.revisionId(), SkipReason.NOT_DRAFT, null, null));
		assertThat(outbox(draft.revisionId())).isEqualTo(2);
	}

	@Test
	void 첨부_실패가_있으면_봉인하되_collection_PARTIAL_overall_NEEDS_REVIEW이고_PENDING이_있으면_봉인하지_않는다() {
		Map<String, Object> raw = item();
		raw.put("ntceSpecDocUrl1", "https://www.g2b.go.kr/file?seq=1");
		raw.put("ntceSpecFileNm1", "과업지시서.hwp");
		Draft failed = draft(raw, true);
		register(failed, raw);
		Draft pending = draft(withNewNo(raw), true);
		register(pending, withNewNo(raw));
		jdbc.update("UPDATE document SET download_status = 'FAILED' WHERE opportunity_revision_id = ?", failed.revisionId());

		Outcome sealed = finalization.finalizeIfReady(failed.revisionId());
		Outcome waiting = finalization.finalizeIfReady(pending.revisionId());

		assertThat(((Outcome.Finalized) sealed).quality()).isEqualTo(new QualityState("NEEDS_REVIEW", "PARTIAL",
			"NOT_STARTED", "NOT_STARTED", "UNREVIEWED"));
		assertThat(waiting).isEqualTo(new Outcome.Skipped(pending.revisionId(), SkipReason.ATTACHMENT_PENDING, "1건", null));
		assertUntouched(pending.revisionId());
	}

	@Test
	void 입력_미확보_해시_불일치_첨부_목록_미완료는_봉인하지_않는다() {
		Draft lookupsMissing = draft(item(), false);
		Draft hashChanged = draft(item(), true);
		jdbc.update("UPDATE opportunity_revision SET input_hash = 'changed' WHERE id = ?", hashChanged.revisionId());
		Map<String, Object> partial = item();
		partial.put("ntceSpecFileNm2", "이름만.pdf");
		Draft listIncomplete = draft(partial, true);

		assertThat(finalization.finalizeIfReady(lookupsMissing.revisionId())).extracting(o -> ((Outcome.Skipped) o).reason())
			.isEqualTo(SkipReason.INPUT_INCOMPLETE);
		assertThat(finalization.finalizeIfReady(hashChanged.revisionId())).extracting(o -> ((Outcome.Skipped) o).reason())
			.isEqualTo(SkipReason.INPUT_HASH_MISMATCH);
		assertThat(finalization.finalizeIfReady(listIncomplete.revisionId()))
			.isEqualTo(new Outcome.Skipped(listIncomplete.revisionId(), SkipReason.ATTACHMENT_LIST_INCOMPLETE,
				"PARTIAL_SPEC_SLOT:ntceSpecDocUrl2", null));
		for (Draft draft : List.of(lookupsMissing, hashChanged, listIncomplete)) {
			assertUntouched(draft.revisionId());
		}
	}

	@Test
	void 같은_공고에_더_큰_버전이_있으면_옛_DRAFT는_봉인하지_않고_최신_버전을_알려준다() {
		Map<String, Object> raw = item();
		Draft older = draft(raw, true);
		Map<String, Object> corrected = new LinkedHashMap<>(raw);
		corrected.put("bidNtceNm", "정정 공고");
		Draft newer = draft(corrected, true, older.opportunityId());

		assertThat(finalization.finalizeIfReady(older.revisionId())).isEqualTo(new Outcome.Skipped(older.revisionId(),
			SkipReason.SUPERSEDED, "더 새 공고 버전이 있음", newer.revisionId()));
		assertUntouched(older.revisionId());
		assertThat(finalization.finalizeIfReady(newer.revisionId())).isInstanceOf(Outcome.Finalized.class);
	}

	@Test
	void 파싱활성시_현재P가_없는_다운로드문서를_봉인하지_않고_OFF정책은_보존한다() {
		Draft draft = downloadedDraft(withNewNo(item()));
		parseScope(true, draft.revisionId());
		try {
			assertThat(finalization.finalizeIfReady(draft.revisionId()))
				.isEqualTo(new Outcome.Skipped(draft.revisionId(), SkipReason.PARSING_INCOMPLETE, "1건", null));
			assertUntouched(draft.revisionId());
		} finally {
			parseScope(false, null);
		}
		assertThat(finalization.finalizeIfReady(draft.revisionId())).isInstanceOf(Outcome.Finalized.class);
	}

	@Test
	void 파싱을_켜도_지정버전이_아닌_DRAFT는_파싱을_기다리지_않고_봉인한다() {
		Draft target = downloadedDraft(withNewNo(item()));
		Draft other = downloadedDraft(withNewNo(item()));
		parseScope(true, target.revisionId());
		try {
			assertThat(finalization.finalizeIfReady(other.revisionId())).isInstanceOf(Outcome.Finalized.class);
			assertThat(finalization.finalizeIfReady(target.revisionId())).isInstanceOf(Outcome.Skipped.class);
		} finally {
			parseScope(false, null);
		}
	}

	@Test
	void 지정버전의_파싱이_종료실패로_끝난_문서는_기다리지_않고_collection_PARTIAL로_봉인한다() {
		Draft draft = downloadedDraft(withNewNo(item()));
		UUID document = jdbc.queryForObject("SELECT id FROM document WHERE opportunity_revision_id = ?", UUID.class,
			draft.revisionId());
		parseScope(true, draft.revisionId());
		try {
			// 진행 중 시도가 있으면 기다린다
			UUID run = IdGenerator.newId();
			jdbc.update("""
				INSERT INTO processing_run (id, opportunity_revision_id, document_id, event_type, run_type, run_status,
				    policy_version, attempt_no, content_version, file_hash, created_at)
				VALUES (?, ?, ?, 'PROCESSING', 'DOCUMENT_PIPELINE', 'QUEUED', 'test', 1, 1, ?, now())
				""", run, draft.revisionId(), document, "a".repeat(64));
			assertThat(finalization.finalizeIfReady(draft.revisionId())).isInstanceOf(Outcome.Skipped.class);

			// 종료 실패(현재 P 없음, 진행 시도 없음)는 성공으로 치지 않고 PARTIAL로 봉인한다
			jdbc.update("UPDATE processing_run SET run_status = 'FAILED', completed_at = now(), error_code = 'AI_FAILED' "
				+ "WHERE id = ?", run);
			Outcome sealed = finalization.finalizeIfReady(draft.revisionId());
			assertThat(sealed).isInstanceOf(Outcome.Finalized.class);
			assertThat(((Outcome.Finalized) sealed).quality().collectionStatus()).isEqualTo("PARTIAL");
		} finally {
			parseScope(false, null);
		}
	}

	private Draft downloadedDraft(Map<String, Object> raw) {
		raw.put("ntceSpecDocUrl1", "https://www.g2b.go.kr/file?seq=1");
		raw.put("ntceSpecFileNm1", "과업지시서.pdf");
		Draft draft = draft(raw, true);
		register(draft, raw);
		UUID object = IdGenerator.newId();
		String hash = "a".repeat(64);
		jdbc.update("""
			INSERT INTO stored_object (id, storage_uri, content_hash, hash_algorithm, byte_size, mime_type,
			 storage_status, retention_class) VALUES (?, ?, ?, 'SHA-256', 100,
			 'application/pdf', 'STORED', 'notice-attachment-v1')
			""", object, "notice-attachments/" + object + ".pdf", hash);
		jdbc.update("UPDATE document SET download_status='DOWNLOADED', stored_object_id=?, content_hash=? "
			+ "WHERE opportunity_revision_id=?", object, hash, draft.revisionId());
		return draft;
	}

	private void parseScope(boolean enabled, UUID revisionId) {
		org.springframework.test.util.ReflectionTestUtils.setField(finalization, "parseEnabled", enabled);
		org.springframework.test.util.ReflectionTestUtils.setField(finalization, "parseRevisionId",
			revisionId == null ? "" : revisionId.toString());
	}

	// ---- 도우미 ----

	private record Draft(UUID opportunityId, UUID revisionId, UUID apiCallId) {
	}

	private void assertUntouched(UUID revisionId) {
		assertThat(jdbc.queryForMap("SELECT revision_status, current_transition_seq FROM opportunity_revision WHERE id = ?",
			revisionId)).containsEntry("revision_status", "DRAFT").containsEntry("current_transition_seq", 1L);
		assertThat(outbox(revisionId)).isZero();
	}

	private int outbox(UUID revisionId) {
		// 신청 단위 A안: 139는 이 공고 버전에 달린 단위 버전 기준(부모 기준 행이 없음도 함께 본다)
		return jdbc.queryForObject("""
			SELECT count(*) FROM notice_outbox_events WHERE aggregate_id = ? OR aggregate_id IN (
			    SELECT id FROM opportunity_revision WHERE parent_opportunity_revision_id = ?)
			""", Integer.class, revisionId, revisionId);
	}

	private static Map<String, Object> item() {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("bidNtceNo", "R26FZ" + UUID.randomUUID().toString().substring(0, 8));
		item.put("bidNtceOrd", "000");
		item.put("bidNtceNm", "최종화 테스트");
		return item;
	}

	private static Map<String, Object> withNewNo(Map<String, Object> raw) {
		Map<String, Object> copy = new LinkedHashMap<>(raw);
		copy.put("bidNtceNo", "R26FZ" + Integer.toHexString(raw.hashCode()));
		return copy;
	}

	private Draft draft(Map<String, Object> raw, boolean lookupsCollected) {
		return draft(raw, lookupsCollected, NoticeRevisionIdempotencyTest.opportunity(jdbc));
	}

	private Draft draft(Map<String, Object> raw, boolean lookupsCollected, UUID opportunityId) {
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
		UUID revisionId = tx.execute(status -> writer.createDraftIfAbsent(draft)).revisionId();
		return new Draft(opportunityId, revisionId, apiCallId);
	}

	private void register(Draft draft, Map<String, Object> raw) {
		tx.executeWithoutResult(status -> registrar.register(draft.revisionId(), raw, draft.apiCallId(), 0));
	}
}
