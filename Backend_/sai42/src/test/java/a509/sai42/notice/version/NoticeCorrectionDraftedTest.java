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
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.outbox.ReanalysisRequest;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.version.NoticeInputComponents.Component;
import a509.sai42.notice.version.NoticeInputComponents.Status;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftOutcome;
import a509.sai42.notice.version.NoticeRevisionWriter.DraftRevision;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 정정 DRAFT 관측 이벤트(139 NOTICE_CORRECTION_DRAFTED, BE3 11-07 합의)와 V202611080100_02 제약.
 * 선행: BE3 V202611072400_03(공용 도메인 OBSERVED·NOTICE_CORRECTION_DRAFTED).
 */
@IntegrationTest
class NoticeCorrectionDraftedTest {

	private static final Instant T = Instant.parse("2026-11-08T01:00:00Z");
	private static final String LIST_SHA = "a".repeat(64);
	private static final String BASIS_SHA = "b".repeat(64);

	@Autowired
	NoticeRevisionWriter revisions;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 공개_버전이_없는_공고의_첫_DRAFT는_정정_이벤트를_남기지_않는다() {
		UUID notice = notice();
		tx.execute(s -> revisions.createOrRefreshDraft(draft(notice, "000", listOnly())));
		assertThat(rows(notice)).isEmpty();
	}

	@Test
	void 공개_공고의_정정_DRAFT는_생성과_입력_변경마다_basis_두_행을_한_번씩_남긴다() {
		UUID notice = notice();
		finalizedV1(notice);

		// 1. 정정 DRAFT 생성(새 차수) → 두 행
		DraftRevision first = draft(notice, "001", listOnly());
		DraftOutcome created = tx.execute(s -> revisions.createOrRefreshDraft(first));
		assertThat(created.created()).isTrue();
		List<Map<String, Object>> rows = rows(notice);
		assertThat(rows).hasSize(2);
		assertThat(rows).extracting(r -> r.get("data_basis")).containsExactlyInAnyOrder("PUBLIC_ONLY", "COMPANY_SHARED");
		for (Map<String, Object> row : rows) {
			assertThat(row.get("trigger_type")).isEqualTo("NOTICE_CORRECTION_DRAFTED");
			assertThat(row.get("event_type")).isEqualTo("notice.correction.drafted.v1");
			assertThat(row.get("change_type")).isEqualTo("MODIFIED");
			assertThat(row.get("aggregate_id")).isEqualTo(created.revisionId());
			assertThat(row.get("source_notice_version_no")).isEqualTo(created.revisionNo());
			assertThat(row.get("source_input_hash")).isEqualTo(first.inputHash());
			assertThat(row.get("company_id")).isNull();
			assertThat(row.get("delivery_status")).isEqualTo("QUEUED");
			ReanalysisRequest payload = jsonMapper.readValue(row.get("payload_json").toString(), ReanalysisRequest.class);
			assertThat(payload.dispatchRequestId()).isEqualTo(row.get("id"));
			assertThat(payload.companyId()).isNull();
			assertThat(payload.trigger()).isEqualTo("NOTICE_CORRECTION_DRAFTED");
			assertThat(payload.changeType()).isEqualTo("MODIFIED");
			assertThat(payload.changedResource().type()).isEqualTo("NOTICE_VERSION");
			assertThat(payload.changedResource().id()).isEqualTo(created.revisionId().toString());
			assertThat(payload.changedResource().version()).isEqualTo(created.revisionNo());
			assertThat(payload.sourceVersions().noticeVersionId()).isEqualTo(created.revisionId());
			assertThat(payload.sourceVersions().noticeVersionNo()).isEqualTo(created.revisionNo());
			assertThat(payload.affectedNoticeIds()).containsExactly(notice);
			assertThat(payload.ready()).isNull();
		}

		// 2. 같은 입력 재관측 → 새 행 없음
		tx.execute(s -> revisions.createOrRefreshDraft(draft(notice, "001", listOnly())));
		assertThat(rows(notice)).hasSize(2);

		// 3. 같은 DRAFT의 입력 변경(조건 조회 결과만 다름) → 갱신 + 두 행 더
		DraftRevision changed = draft(notice, "001", withBasisAmount());
		DraftOutcome refreshed = tx.execute(s -> revisions.createOrRefreshDraft(changed));
		assertThat(refreshed.refreshed()).isTrue();
		assertThat(refreshed.revisionId()).isEqualTo(created.revisionId());
		assertThat(rows(notice)).hasSize(4);
		assertThat(rows(notice)).filteredOn(r -> changed.inputHash().equals(r.get("source_input_hash"))).hasSize(2);
	}

	@Test
	void OBSERVED는_정정_DRAFT_행만_작업_ID_없이_전달_완료로_닫을_수_있다() {
		UUID notice = notice();
		finalizedV1(notice);
		tx.execute(s -> revisions.createOrRefreshDraft(draft(notice, "001", listOnly())));
		UUID row = (UUID) rows(notice).getFirst().get("id");

		jdbc.update("""
			UPDATE notice_outbox_events SET delivery_status = 'DELIVERED', disposition = 'OBSERVED', delivered_at = now()
			WHERE id = ?
			""", row);
		assertThat(jdbc.queryForObject("SELECT delivery_status FROM notice_outbox_events WHERE id = ?", String.class, row))
			.isEqualTo("DELIVERED");

		// 다른 트리거는 OBSERVED로 닫을 수 없고, 정정 DRAFT 행은 input_hash가 반드시 있어야 한다
		UUID created = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO notice_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, opportunity_id,
			    data_basis, trigger_type, change_type, source_notice_version_no, payload_json, occurred_at)
			VALUES (?, 'BE2', 'notice.version.created.v1', 'NOTICE_VERSION', ?, ?, 'PUBLIC_ONLY', 'NOTICE_VERSION_CREATED',
			        'ADDED', 9, '{}'::jsonb, now())
			""", created, IdGenerator.newId(), notice);
		assertThatThrownBy(() -> jdbc.update("""
			UPDATE notice_outbox_events SET delivery_status = 'DELIVERED', disposition = 'OBSERVED', delivered_at = now()
			WHERE id = ?
			""", created)).isInstanceOf(DataAccessException.class).hasMessageContaining("ck_ntc_outbox_observed_only_correction");
		assertThatThrownBy(() -> jdbc.update("""
			INSERT INTO notice_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, opportunity_id,
			    data_basis, trigger_type, change_type, source_notice_version_no, payload_json, occurred_at)
			VALUES (?, 'BE2', 'notice.correction.drafted.v1', 'NOTICE_VERSION', ?, ?, 'PUBLIC_ONLY',
			        'NOTICE_CORRECTION_DRAFTED', 'MODIFIED', 9, '{}'::jsonb, now())
			""", IdGenerator.newId(), IdGenerator.newId(), notice))
			.isInstanceOf(DataAccessException.class).hasMessageContaining("ck_ntc_outbox_correction_drafted_required");
	}

	// ---- 도우미 ----

	private List<Map<String, Object>> rows(UUID notice) {
		return jdbc.queryForList("""
			SELECT * FROM notice_outbox_events WHERE opportunity_id = ? AND trigger_type = 'NOTICE_CORRECTION_DRAFTED'
			ORDER BY created_at, data_basis
			""", notice);
	}

	private static NoticeInputComponents listOnly() {
		return NoticeInputComponents.listItemOnly(NoticeInputComponents.SCHEMA_G2B_SERVC_V1, LIST_SHA);
	}

	private static NoticeInputComponents withBasisAmount() {
		return NoticeInputComponents.of(NoticeInputComponents.SCHEMA_G2B_SERVC_V1, LIST_SHA, Component.collected(BASIS_SHA),
			Component.of(Status.NOT_COLLECTED), Component.of(Status.NOT_COLLECTED));
	}

	private static DraftRevision draft(UUID notice, String order, NoticeInputComponents input) {
		return new DraftRevision(notice, order, null, "용역", "정정 시험", null, input, "test-structure",
			"canonical-" + order, Map.of(), List.of(), QualityState.initialCollecting(), T);
	}

	private UUID notice() {
		UUID id = IdGenerator.newId();
		String key = "R26CD" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, key, Timestamp.from(T), Timestamp.from(T), key);
		return id;
	}

	/** 공개 버전 1(차수 000, FINALIZED). 값은 테이블 제약만 만족하는 테스트 전용 값. */
	private void finalizedV1(UUID notice) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '공개 공고', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, notice, "in-" + id, "cn-" + id, Timestamp.from(T));
	}
}
