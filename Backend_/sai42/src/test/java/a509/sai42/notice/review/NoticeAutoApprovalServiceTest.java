package a509.sai42.notice.review;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.quality.NoticeQualityPolicy;
import a509.sai42.notice.quality.QualityState;
import a509.sai42.notice.quality.QualityTransitionService;
import a509.sai42.notice.quality.QualityTransitionService.Actor;
import a509.sai42.notice.quality.QualityTransitionService.Reason;
import a509.sai42.notice.review.NoticeAutoApprovalService.Approval;
import a509.sai42.notice.review.NoticeAutoApprovalService.Result;
import a509.sai42.notice.structuring.InputSelectionAutoRule;
import a509.sai42.notice.structuring.NoticeAdoptionService;
import a509.sai42.notice.structuring.NoticeResultSetStore;
import a509.sai42.notice.structuring.NoticeResultSetStore.Area;
import a509.sai42.notice.structuring.NoticeResultSetStore.Input;
import a509.sai42.notice.structuring.NoticeResultSetStore.InputRef;
import a509.sai42.notice.structuring.NoticeResultSetStore.Outcome;
import a509.sai42.notice.structuring.NoticeResultSetStore.SetSpec;
import a509.sai42.notice.structuring.PostprocessRequest;
import a509.sai42.notice.structuring.ReviewAggregationAutoRule;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 채택 뒤 품질 처리(단계 완료 기록·시스템 자동 승인)를 실제 채택 체인으로 확인한다(11-11 팀 결정 1번).
 */
@IntegrationTest
@TestPropertySource(properties = "sai42.notice.review.auto-approve.enabled=true")
class NoticeAutoApprovalServiceTest {

	private static final Instant T = Instant.parse("2026-11-11T04:00:00Z");
	private static final String FILE = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";
	private static final String SEAL_SCHEMA = "notice-result-set-seal/v2";

	@Autowired
	NoticeAutoApprovalService service;

	@Autowired
	a509.sai42.notice.structuring.NoticeStructuringAdoptionStep adoptionStep;

	@Test
	void 채택은_됐는데_품질_처리가_빠진_버전은_구조화_없이_품질_처리만_다시_실행한다() {
		// 채택 커밋 뒤 품질 처리가 실패한 상태와 같다: 채택만 있고 단계 완료·승인 기록이 없다
		UUID revision = adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)));
		long attemptsBefore = jdbc.queryForObject("""
			SELECT count(*) FROM processing_run WHERE opportunity_revision_id = ? AND event_type = 'PROCESSING'""", Long.class,
			revision);

		var results = adoptionStep.retryAfterAdoption(100_000);

		assertThat(results.get(revision).approval()).isEqualTo(Approval.APPROVED);
		assertThat(results.get(revision).stagesMarked()).isTrue();
		// 구조화 시도는 새로 만들지 않는다
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM processing_run WHERE opportunity_revision_id = ? AND event_type = 'PROCESSING'""", Long.class,
			revision)).isEqualTo(attemptsBefore);
		// 다시 돌려도 더 할 일이 없다
		assertThat(service.pendingAfterAdoption(100_000)).doesNotContain(revision);
	}

	@Test
	void 채택_뒤_재처리_대상은_커서_다음_버전부터_id_순으로_이어_볼_수_있다() {
		adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)));
		adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)));

		List<UUID> all = service.pendingAfterAdoption(100_000);
		assertThat(all).hasSizeGreaterThanOrEqualTo(2).isSortedAccordingTo((a, b) -> a.toString().compareTo(b.toString()));
		// 첫 버전을 커서로 주면 그 버전은 빠지고 나머지가 같은 순서로 나온다(앞쪽 버전이 그대로 남아도 뒤쪽에 도달한다)
		assertThat(service.pendingAfterAdoption(100_000, all.getFirst())).containsExactlyElementsOf(all.subList(1, all.size()));
		assertThat(service.pendingAfterAdoption(1, all.getFirst())).containsExactly(all.get(1));
		assertThat(service.pendingAfterAdoption(100_000, all.getLast())).isEmpty();
	}

	@Autowired
	InputSelectionAutoRule s1Rule;

	@Autowired
	ReviewAggregationAutoRule s2Rule;

	@Autowired
	NoticeAdoptionService adoption;

	@Autowired
	NoticeResultSetStore store;

	@Autowired
	NoticeParseResultStore parseStore;

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	QualityTransitionService transitions;

	@Autowired
	NoticeAdoptionReader adoptions;

	@Autowired
	NamedParameterJdbcTemplate namedJdbc;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 채택_뒤_단계_완료를_남기고_조건이_맞으면_SYSTEM으로_자동_승인해_READY가_된다() {
		UUID revision = adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1), new Area("ELIGIBILITY", "SUCCEEDED", 1)));

		Result result = service.afterAdoption(revision);

		assertThat(result.stagesMarked()).isTrue();
		assertThat(result.approval()).isEqualTo(Approval.APPROVED);
		assertThat(result.quality().reviewStatus()).isEqualTo("APPROVED");
		assertThat(result.quality().overallStatus()).isEqualTo("READY");
		Map<String, Object> last = jdbc.queryForMap("""
			SELECT actor_type, actor_ref, reason_code, reason_text FROM processing_run
			WHERE opportunity_revision_id = ? AND event_type = 'QUALITY_TRANSITION' ORDER BY transition_seq DESC LIMIT 1""",
			revision);
		assertThat(last).containsEntry("actor_type", "SYSTEM").containsEntry("actor_ref", NoticeAutoApprovalService.RULE_VERSION)
			.containsEntry("reason_code", NoticeAutoApprovalService.REASON_AUTO_APPROVED);
		assertThat((String) last.get("reason_text")).contains("rule=" + NoticeAutoApprovalService.RULE_VERSION, "pointerSeq=1");
		// 다시 불러도 전이를 더 만들지 않는다
		long seq = seq(revision);
		Result again = service.afterAdoption(revision);
		assertThat(again.approval()).isEqualTo(Approval.ALREADY_APPROVED);
		assertThat(seq(revision)).isEqualTo(seq);
	}

    @Test
    void pinned_recovery_approves_only_the_selected_revision() {
        UUID selected=adoptedRevision(List.of(new Area("TASK","SUCCEEDED",1)));
        UUID other=adoptedRevision(List.of(new Area("TASK","SUCCEEDED",1)));
        var scoped=new NoticeAutoApprovalService(true,namedJdbc,transitions,adoptions,s1Rule,Clock.systemUTC());
        org.springframework.test.util.ReflectionTestUtils.setField(scoped,"recoveryRevisionId",selected);
        assertThat(tx.execute(s -> scoped.afterAdoption(other)).approval()).isEqualTo(Approval.DISABLED);
        assertThat(scoped.pendingAfterAdoption(100_000)).contains(selected).doesNotContain(other);
        assertThat(tx.execute(s -> scoped.afterAdoption(selected)).approval()).isEqualTo(Approval.APPROVED);
        assertThat(transitions.current(other).reviewStatus()).isEqualTo("UNREVIEWED");
    }

	@Test
	void 스위치가_꺼져_있으면_단계_완료만_남기고_승인하지_않는다() {
		UUID revision = adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)));
		NoticeAutoApprovalService disabled = new NoticeAutoApprovalService(false, namedJdbc, transitions, adoptions, s1Rule,
			Clock.systemUTC());

		// 직접 만든 객체라 프록시가 없어 트랜잭션을 시험에서 연다
		// 채택 뒤 처리 전: 단계가 미완료라 다시 처리할 대상에 나온다
		assertThat(disabled.pendingAfterAdoption(100_000)).contains(revision);
		Result result = tx.execute(s -> disabled.afterAdoption(revision));
		// 단계 완료 뒤 스위치가 꺼져 있으면 더는 대상이 아니고, 켜진 서비스에서는 승인 대상으로 다시 나온다(스위치를 나중에 켠 경우)
		assertThat(disabled.pendingAfterAdoption(100_000)).doesNotContain(revision);
		assertThat(service.pendingAfterAdoption(100_000)).contains(revision);

		assertThat(result.stagesMarked()).isTrue();
		assertThat(result.approval()).isEqualTo(Approval.DISABLED);
		assertThat(result.quality()).extracting(QualityState::extractionStatus, QualityState::normalizationStatus,
			QualityState::reviewStatus, QualityState::overallStatus)
			.containsExactly("SUCCEEDED", "SUCCEEDED", "UNREVIEWED", "NOT_READY");
	}

	@Test
	void 채택이_없거나_문서_보류가_있거나_사람_검수_결정이_있으면_자동_승인하지_않는다() {
		UUID noAdoption = revision();
		document(noAdoption);
		assertThat(service.afterAdoption(noAdoption)).extracting(Result::approval, Result::reason)
			.containsExactly(Approval.NOT_ELIGIBLE, "NO_ADOPTION");

		// 채택 뒤 새 문서가 들어와 파싱 대기(S1 보류)
		UUID heldInput = adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)));
		document(heldInput);
		Result held = service.afterAdoption(heldInput);
		assertThat(held.approval()).isEqualTo(Approval.NOT_ELIGIBLE);
		assertThat(held.reason()).isEqualTo("INPUT_HELD:DOCUMENT_PARSE_PENDING");
		assertThat(held.stagesMarked()).isFalse();

		// 채택 뒤 새 문서가 들어와 파싱까지 끝남(S1 보류는 아니지만 채택한 S1이 지금 문서 전체가 아님)
		UUID stale = adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)));
		parse(stale, document(stale));
		Result staleResult = service.afterAdoption(stale);
		assertThat(staleResult).extracting(Result::approval, Result::reason)
			.containsExactly(Approval.NOT_ELIGIBLE, InputSelectionAutoRule.INPUT_SELECTION_STALE);
		assertThat(staleResult.stagesMarked()).isFalse();

		// 사람이 이미 반려
		UUID rejected = adoptedRevision(List.of(new Area("TASK", "SUCCEEDED", 1)));
		QualityState current = transitions.current(rejected);
		tx.executeWithoutResult(s -> transitions.transition(rejected, NoticeQualityPolicy.withStages(
				current.collectionStatus(), current.extractionStatus(), current.normalizationStatus(), "REJECTED"),
			"test-reject:" + rejected, new Actor(Actor.Type.USER, "operator-1"), new Reason("NOTICE_REVIEW_REJECTED", "반려"),
			NoticeQualityPolicy.VERSION, T));
		assertThat(service.afterAdoption(rejected)).extracting(Result::approval, Result::reason)
			.containsExactly(Approval.NOT_ELIGIBLE, "REVIEW_DECIDED:REJECTED");
	}

	// ---- 도우미: 문서 파싱 → S1 → 시도 → R(봉인 v2) → S2 → 묶음 → 채택 ----

	private UUID adoptedRevision(List<Area> areas) {
		UUID revision = revision();
		UUID doc = document(revision);
		parse(revision, doc);
		var s1 = s1Rule.select(revision);
		assertThat(s1.selected()).isTrue();
		List<Map<String, Object>> items = jdbc.queryForList("""
			SELECT input_key, content_fingerprint FROM notice_input_selection_item WHERE input_selection_id = ?""",
			s1.inputSelectionId());
		String key = (String) items.getFirst().get("input_key");
		var attempt = store.startAttempt(revision, "structuring/v2", List.of(new InputRef(key, FILE)), T);
		assertThat(store.markProcessing(attempt.runId(), "job-" + attempt.runId(), T)).isTrue();
		Map<String, Object> parse = jdbc.queryForMap(
			"SELECT id, document_id FROM notice_document_parse_result WHERE parse_result_id = ?", key.substring(6));
		UUID set = store.open(revision, attempt.runId(), new SetSpec("AI_STRUCTURING", "ai-1", "postprocess/v2",
				Map.of("pipeline", "p1"), "res-" + attempt.runId(), "a".repeat(64)),
			List.of(new Input(key, "DOCUMENT", (UUID) parse.get("document_id"), (UUID) parse.get("id"), null, FILE, Map.of())));
		Map<String, Object> scope = new LinkedHashMap<>();
		scope.put("parseResultId", key.substring(6));
		scope.put("contentFingerprint", FILE);
		scope.put("requiredAreas", PostprocessRequest.AREAS);
		store.storeItems(set, List.of(new Outcome(key, "PROCESSED", true, scope)), areas, List.of());
		store.seal(set, "c-" + set, SEAL_SCHEMA);
		var s2 = s2Rule.aggregate(revision, s1.inputSelectionId(), set, Map.of());
		assertThat(s2.adopted()).isTrue();
		UUID bundle = adoption.bundle(revision, s2.reviewSnapshotId(), null, null, "NOT_READY");
		adoption.adopt(revision, bundle, "SYSTEM", "test", "INITIAL", T);
		return revision;
	}

	private long seq(UUID revision) {
		return jdbc.queryForObject("SELECT current_transition_seq FROM opportunity_revision WHERE id = ?", Long.class, revision);
	}

	private void parse(UUID revision, UUID document) {
		UUID run = recorder.start(revision, document, 1, FILE, "test-policy", T).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, T, T.plus(Duration.ofMinutes(5)))).isTrue();
		String prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
		Map<String, Object> block = new LinkedHashMap<>();
		block.put("blockId", "b-0001");
		block.put("order", 1);
		block.put("kind", "TEXT");
		block.put("locationKind", "PDF_BLOCK");
		block.put("location", Map.of("page", 1, "block", 1));
		block.put("text", "입찰 참가자격");
		Map<String, Object> parsed = new LinkedHashMap<>();
		parsed.put("parseResultId", prs);
		parsed.put("fileSha256", FILE);
		parsed.put("documentStatus", "PARSED");
		parsed.put("coverage", Map.of("state", "COMPLETE", "missingUnits", List.of(), "reasons", List.of()));
		parsed.put("blocks", List.of(block));
		Map<String, Object> envelope = new LinkedHashMap<>();
		envelope.put("aiJobId", job);
		envelope.put("file", Map.of("sha256", FILE, "detectedFormat", "PDF"));
		envelope.put("parsedDocument", parsed);
		byte[] raw = jsonMapper.writeValueAsString(envelope).getBytes(StandardCharsets.UTF_8);
		parseStore.accept(run, new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARSED, "COMPLETE", "a".repeat(64),
			"pipe-1", "b".repeat(64)), null);
		jdbc.update("UPDATE document SET extraction_status = 'SUCCEEDED' WHERE id = ?", document);
	}

	private UUID document(UUID revision) {
		UUID object = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO stored_object (id, content_hash, hash_algorithm, byte_size, storage_status, retention_class,
			                           storage_uri, mime_type)
			VALUES (?, ?, 'SHA-256', 2494, 'STORED', 'notice-attachment-v1', ?, 'application/pdf')
			""", object, FILE, "notice-attachments/2026/11/" + UUID.randomUUID() + ".pdf");
		UUID document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, stored_object_id,
			                      content_hash)
			VALUES (?, ?, ?, 'SPECIFICATION_ATTACHMENT', '제안요청서.pdf', 'https://www.g2b.go.kr/f',
			        '[]'::jsonb, 'DOWNLOADED', 'NOT_STARTED', 'ACTIVE', ?, ?)
			""", document, revision, "ntceSpecDocUrl" + UUID.randomUUID().toString().substring(0, 6), object, FILE);
		return document;
	}

	/** 공고 확정 버전 + seq=1 초기 015(수집 SUCCEEDED, 추출·정규화 NOT_STARTED, 검수 UNREVIEWED). */
	private UUID revision() {
		UUID opportunity = IdGenerator.newId();
		String key = "R26AA" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunity, key, Timestamp.from(T), Timestamp.from(T), key);
		QualityState quality = NoticeQualityPolicy.withStages("SUCCEEDED", "NOT_STARTED", "NOT_STARTED", "UNREVIEWED");
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '자동 승인 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        CAST(? AS jsonb), ?, 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, "in-" + id, "cn-" + id, jsonMapper.writeValueAsString(quality.stateJson()),
			quality.overallStatus(), Timestamp.from(T));
		tx.executeWithoutResult(status -> transitions.recordInitial(id, quality, new Actor(Actor.Type.SYSTEM, "test"),
			new Reason("TEST", "초기"), NoticeQualityPolicy.VERSION, T));
		return id;
	}
}
