package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.notice.parse.NoticeParseResultStore;
import a509.sai42.notice.quality.DocumentProcessingRunRecorder;
import a509.sai42.notice.structuring.NoticeStructuringTargetQuery.Target;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 구조화 실행기 앞 구간: 처리할 공고 버전 고르기를 실제 DB로 확인한다.
 */
@IntegrationTest
class NoticeStructuringTargetQueryTest {

	private static final Instant T = Instant.parse("2026-11-11T01:00:00Z");
	private static final String FILE = "21b8bf56e4bb082b749bc4400c8d54b7d27bf41968aba5e8f31546f6b37bed91";

	@Autowired
	NoticeStructuringTargetQuery targets;

	@Autowired
	NoticeResultSetStore attempts;

	@Autowired
	NoticeParseResultStore parseStore;

	@Autowired
	DocumentProcessingRunRecorder recorder;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Test
	void 파싱이_끝난_현재_확정_공고만_고르고_채택_실행중_시도_유료_호출_파싱_대기는_뺀다() {
		// 대상: 확정·파싱 끝남·채택 없음
		UUID ready = revision(opportunity("ANNOUNCEMENT", "ACTIVE"), 1, "FINALIZED");
		parsedDocument(ready, "SUCCEEDED");
		// 문서는 있지만 파싱 중
		UUID parsing = revision(opportunity("ANNOUNCEMENT", "ACTIVE"), 1, "FINALIZED");
		parsedDocument(parsing, "SUCCEEDED");
		document(parsing, "DOWNLOADED", "RUNNING");
		// 문서가 없음(현재 P 없음)
		UUID noDocument = revision(opportunity("ANNOUNCEMENT", "ACTIVE"), 1, "FINALIZED");
		// 더 새 확정 버전이 있는 옛 버전
		UUID opportunity = opportunity("ANNOUNCEMENT", "ACTIVE");
		UUID old = revision(opportunity, 1, "FINALIZED");
		parsedDocument(old, "SUCCEEDED");
		UUID latest = revision(opportunity, 2, "FINALIZED");
		parsedDocument(latest, "SUCCEEDED");
		// 취소된 공고
		UUID cancelled = revision(opportunity("ANNOUNCEMENT", "CANCELLED"), 1, "FINALIZED");
		parsedDocument(cancelled, "SUCCEEDED");
		// 실행 중 시도가 있음
		UUID running = revision(opportunity("ANNOUNCEMENT", "ACTIVE"), 1, "FINALIZED");
		parsedDocument(running, "SUCCEEDED");
		attempts.startAttempt(running, "structuring/v2", List.of(), T);
		// 시도 3회를 다 씀
		UUID exhausted = revision(opportunity("ANNOUNCEMENT", "ACTIVE"), 1, "FINALIZED");
		parsedDocument(exhausted, "SUCCEEDED");
		for (int i = 0; i < 3; i++) {
			var a = attempts.startAttempt(exhausted, "structuring/v2", List.of(), T);
			attempts.finishAttempt(a.runId(), "FAILED", T, "TEST", null);
		}
		// 실패한 시도가 1회 있음(자동 재시도 가능)
		UUID retry = revision(opportunity("ANNOUNCEMENT", "ACTIVE"), 1, "FINALIZED");
		parsedDocument(retry, "SUCCEEDED");
		var failed = attempts.startAttempt(retry, "structuring/v2", List.of(), T);
		attempts.finishAttempt(failed.runId(), "FAILED", T, "AI_POSTPROCESS_REJECTED", null);

		List<UUID> picked = targets.next(1000).stream().map(Target::revisionId).toList();

		assertThat(picked).contains(ready, latest, retry)
			.doesNotContain(parsing, noDocument, old, cancelled, running, exhausted);
		assertThat(targets.next(1000).stream().filter(t -> t.revisionId().equals(retry)).findFirst().orElseThrow()
			.attempts()).isEqualTo(1);
	}

    @Test
    void explicit_recovery_is_one_use_and_never_enables_general_selection() {
        UUID rev = revision(opportunity("ANNOUNCEMENT", "ACTIVE"), 1, "FINALIZED");
        parsedDocument(rev, "SUCCEEDED");
        for (int i=0; i<3; i++) {
            var a=attempts.startAttempt(rev,"structuring/v2",List.of(),T);
            attempts.finishAttempt(a.runId(),"FAILED",T,"AREA_NOT_ADOPTED:ELIGIBILITY",null);
        }
        UUID operator=IdGenerator.newId();
        jdbc.update("""
            INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
            VALUES(?,?,'example.test','Fixture','not-a-password','OPERATOR','ACTIVE',now())
            """,operator,operator+"@example.test");
        assertThatThrownBy(() -> attempts.startAttempt(rev,"structuring/v2",List.of(),T));
        assertThatThrownBy(() -> jdbc.queryForObject("SELECT fn_be2_approve_structuring_recovery(?,?,?)",UUID.class,
            rev,UUID.randomUUID(),"fixed source selection, one model call only"));
        UUID approval=jdbc.queryForObject("SELECT fn_be2_approve_structuring_recovery(?,?,?)",UUID.class,
            rev,operator,"fixed source selection, one model call only");
        assertThat(targets.next(1000).stream().map(Target::revisionId)).doesNotContain(rev);
        assertThat(targets.next(1000,rev).stream().map(Target::revisionId)).containsExactly(rev);
        assertThatThrownBy(() -> jdbc.update("UPDATE notice_structuring_retry_approval SET recovery_expires_at=now() WHERE id=?",approval));
        var extra=attempts.startAttempt(rev,"structuring/v2",List.of(),T);
        attempts.finishAttempt(extra.runId(),"FAILED",T,"AREA_NOT_ADOPTED:ELIGIBILITY",null);
        assertThat(jdbc.queryForObject("SELECT consumed_by_run FROM notice_structuring_retry_approval WHERE id=?",UUID.class,approval))
            .isEqualTo(extra.runId());
        assertThatThrownBy(() -> attempts.startAttempt(rev,"structuring/v2",List.of(),T));
        assertThatThrownBy(() -> jdbc.queryForObject("SELECT fn_be2_approve_structuring_recovery(?,?,?)",UUID.class,
            rev,operator,"another recovery must be denied after use"));
        assertThat(targets.next(1000,rev)).isEmpty();
    }

	@Test
	void 전체_모드는_서비스_범위_안이고_마감_12시간_전인_공고만_마감_가까운_순으로_고르고_지정_목록은_그대로다() {
		Instant now = Instant.now();
		UUID soon = bareRevision();
		StructuringTargetFixture.eligible(jdbc, soon, now.plus(Duration.ofHours(13)));
		// 마감까지 12시간이 안 남으면 전체 모드에서 뺀다(구조화·분석 전에 마감)
		UUID tooSoon = bareRevision();
		StructuringTargetFixture.eligible(jdbc, tooSoon, now.plus(Duration.ofHours(6)));
		UUID later = bareRevision();
		StructuringTargetFixture.eligible(jdbc, later, now.plus(Duration.ofDays(3)));
		// 제외: 범위 밖·검토 필요·분류 전·마감 지남·마감 없음·마감 시각 못 읽음
		UUID outOfScope = bareRevision();
		StructuringTargetFixture.classify(jdbc, outOfScope, "OUT_OF_SERVICE_SCOPE");
		StructuringTargetFixture.deadline(jdbc, outOfScope, now.plus(Duration.ofDays(3)));
		UUID reviewRequired = bareRevision();
		StructuringTargetFixture.classify(jdbc, reviewRequired, "REVIEW_REQUIRED");
		StructuringTargetFixture.deadline(jdbc, reviewRequired, now.plus(Duration.ofDays(3)));
		UUID unclassified = bareRevision();
		StructuringTargetFixture.deadline(jdbc, unclassified, now.plus(Duration.ofDays(3)));
		UUID closed = bareRevision();
		StructuringTargetFixture.eligible(jdbc, closed, now.minus(Duration.ofHours(1)));
		UUID noDeadline = bareRevision();
		StructuringTargetFixture.classify(jdbc, noDeadline, "IN_SERVICE_SCOPE");
		UUID unreadDeadline = bareRevision();
		StructuringTargetFixture.eligible(jdbc, unreadDeadline, null);

		List<UUID> picked = targets.next(100_000).stream().map(Target::revisionId).toList();

		assertThat(picked).contains(soon, later)
			.doesNotContain(outOfScope, reviewRequired, unclassified, closed, noDeadline, unreadDeadline, tooSoon);
		assertThat(picked.indexOf(soon)).isLessThan(picked.indexOf(later));

		// 지정 목록(·복구) 경로는 범위·마감과 상관없이 그대로 고른다(확정 시각 순)
		List<UUID> listed = List.of(later, tooSoon, outOfScope, reviewRequired, unclassified, closed, noDeadline, unreadDeadline);
		assertThat(targets.next(100_000, listed).stream().map(Target::revisionId).toList())
			.containsExactlyInAnyOrderElementsOf(listed);
		assertThat(targets.next(100_000, outOfScope)).extracting(Target::revisionId).containsExactly(outOfScope);
		// 공유 DB: 이 시험의 공고가 다른 시험의 전체 모드 대상 순서를 앞지르지 않게 대상에서 뺀다
		jdbc.update("UPDATE opportunity SET record_status = 'CANCELLED' WHERE id IN (SELECT opportunity_id FROM opportunity_revision WHERE id IN (?, ?))",
			soon, later);
	}

	// ---- 도우미 ----

	private void parsedDocument(UUID revision, String extractionStatus) {
		UUID document = document(revision, "DOWNLOADED", "NOT_STARTED");
		UUID run = recorder.start(revision, document, 1, FILE, "test-policy", T).runId();
		String job = "apj-" + UUID.randomUUID().toString().substring(0, 8);
		assertThat(recorder.markProcessing(run, job, T, T.plus(Duration.ofMinutes(1)))).isTrue();
		String prs = "prs-" + UUID.randomUUID().toString().replace("-", "");
		parseStore.accept(run, parsed(prs, job), null);
		jdbc.update("UPDATE document SET extraction_status = ? WHERE id = ?", extractionStatus, document);
	}

	private UUID document(UUID revision, String downloadStatus, String extractionStatus) {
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
			        '[]'::jsonb, ?, ?, 'ACTIVE', ?, ?)
			""", document, revision, "ntceSpecDocUrl" + UUID.randomUUID().toString().substring(0, 6), downloadStatus,
			extractionStatus, object, FILE);
		return document;
	}

	private VerifiedResult parsed(String prs, String job) {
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
		return new VerifiedResult(raw, prs, "a".repeat(64), DocumentStatus.PARSED, "COMPLETE", "a".repeat(64), "pipe-1",
			"b".repeat(64));
	}

	private UUID opportunity(String unitType, String recordStatus) {
		UUID id = IdGenerator.newId();
		String key = "R26TQ" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, ?, 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), recordStatus, unitType, key,
			"APPLICATION_UNIT".equals(unitType) ? "DEFAULT" : "");
		return id;
	}

	private UUID revision(UUID opportunityId, int revisionNo, String status) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, ?, '000', '구조화 대상 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', ?, ?)
			""", id, opportunityId, revisionNo, "in-" + id, "cn-" + id, status,
			"FINALIZED".equals(status) ? Timestamp.from(T.plusSeconds(revisionNo)) : null);
		if ("FINALIZED".equals(status)) {
			// 실행기 전체 모드 대상 조건(서비스 범위 안 + 마감 전)
			StructuringTargetFixture.eligible(jdbc, id, Instant.now().plus(Duration.ofDays(30)));
		}
		return id;
	}

	/** 범위·마감 조건 없이 만든 확정 버전(파싱 끝남). */
	private UUID bareRevision() {
		UUID id = IdGenerator.newId();
		UUID opportunityId = opportunity("ANNOUNCEMENT", "ACTIVE");
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '구조화 대상 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunityId, "in-" + id, "cn-" + id, Timestamp.from(T));
		parsedDocument(id, "SUCCEEDED");
		return id;
	}
}
