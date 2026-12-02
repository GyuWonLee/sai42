package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.notice.query.NoticeEvidenceService.EvidenceItem;
import a509.sai42.notice.query.NoticeEvidenceService.PublicEvidence;
import a509.sai42.notice.query.NoticeEvidenceService.Status;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 공고 근거 공개 조회(3.12)를 실제 DB(002·003·006·009)로 확인한다.
 */
@IntegrationTest
class NoticeEvidenceServiceTest {

	private static final Instant T = Instant.parse("2026-11-05T01:00:00Z");

	@Autowired
	NoticeEvidenceService evidence;

	@Autowired
	UserRepository users;

	@Autowired
	JdbcTemplate jdbc;

	UUID userId;

	@BeforeEach
	void setUp() {
		userId = users.save(User.signUp("evidence-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "{bcrypt}not-used",
			Instant.now())).getId();
	}

	@Test
	void 현재_공개_버전의_근거만_주고_사용할_수_없는_근거는_인용문과_위치를_숨긴다() {
		UUID notice = opportunity();
		UUID oldVersion = revision(notice, 1, "FINALIZED", "NOT_READY");
		UUID current = revision(notice, 2, "FINALIZED", "NOT_READY");
		UUID oldDoc = document(oldVersion, "ntceSpecDocUrl1", "ACTIVE");
		span(oldDoc, "old", "AVAILABLE");
		UUID doc = document(current, "ntceSpecDocUrl1", "ACTIVE");
		UUID available = span(doc, "a", "AVAILABLE");
		UUID sourceDeleted = span(doc, "b", "SOURCE_DELETED");
		UUID deletedDoc = document(current, "ntceSpecDocUrl2", "DELETED");
		UUID onDeletedDoc = span(deletedDoc, "c", "AVAILABLE");

		PublicEvidence result = evidence.publicEvidence(userId, notice);

		assertThat(result.noticeVersionId()).isEqualTo(current);
		assertThat(result.overallStatus()).isEqualTo("NOT_READY");
		assertThat(result.items()).extracting(EvidenceItem::evidenceId)
			.containsExactlyInAnyOrder(available, sourceDeleted, onDeletedDoc);
		EvidenceItem shown = item(result, available);
		assertThat(shown.status()).isEqualTo(Status.AVAILABLE);
		assertThat(shown.quoteText()).isEqualTo("인용 a");
		assertThat(shown.pageNo()).isEqualTo(3);
		assertThat(shown.location()).containsEntry("page", 3);
		assertThat(shown.originalName()).isEqualTo("과업지시서.hwp");
		for (UUID hidden : new UUID[] {sourceDeleted, onDeletedDoc}) {
			EvidenceItem item = item(result, hidden);
			// 파기 확인(007 DELETED) 없이 SOURCE_DELETED만으로 DELETED라 하지 않는다
			assertThat(item.status()).isEqualTo(Status.BLOCKED);
			assertThat(item.quoteText()).isNull();
			assertThat(item.pageNo()).isNull();
			assertThat(item.location()).isNull();
			assertThat(item.contentHash()).isNull();
			assertThat(item.originalName()).isNull();
		}
	}

	@Test
	void 공고_품질이_BLOCKED면_모든_근거를_숨긴다() {
		UUID notice = opportunity();
		UUID version = revision(notice, 1, "FINALIZED", "BLOCKED");
		UUID span = span(document(version, "ntceSpecDocUrl1", "ACTIVE"), "a", "AVAILABLE");

		PublicEvidence result = evidence.publicEvidence(userId, notice);

		assertThat(result.overallStatus()).isEqualTo("BLOCKED");
		assertThat(item(result, span).status()).isEqualTo(Status.BLOCKED);
		assertThat(item(result, span).quoteText()).isNull();
	}

	@Test
	void 공고가_없으면_404_공개_버전이_없으면_409로_상세와_같다() {
		UUID draftOnly = opportunity();
		revision(draftOnly, 1, "DRAFT", "NOT_READY");

		assertThatThrownBy(() -> evidence.publicEvidence(userId, IdGenerator.newId()))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.RESOURCE_NOT_FOUND));
		assertThatThrownBy(() -> evidence.publicEvidence(userId, draftOnly))
			.isInstanceOfSatisfying(BusinessException.class,
				e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.STATE_CONFLICT));
	}

	@Test
	void 상태_매핑은_파기_확인만_DELETED이고_파일_삭제_대기_실패는_BLOCKED다() {
		assertThat(NoticeEvidenceService.status("SOURCE_DELETED", "ACTIVE", "DELETED", false)).isEqualTo(Status.DELETED);
		assertThat(NoticeEvidenceService.status("SOURCE_DELETED", "ACTIVE", "STORED", false)).isEqualTo(Status.BLOCKED);
		assertThat(NoticeEvidenceService.status("SOURCE_DELETED", "ACTIVE", null, false)).isEqualTo(Status.BLOCKED);
		assertThat(NoticeEvidenceService.status("AVAILABLE", "ACTIVE", "DELETE_PENDING", false)).isEqualTo(Status.BLOCKED);
		assertThat(NoticeEvidenceService.status("AVAILABLE", "ACTIVE", "DELETE_FAILED", false)).isEqualTo(Status.BLOCKED);
		assertThat(NoticeEvidenceService.status("AVAILABLE", "ACTIVE", "STORED", false)).isEqualTo(Status.AVAILABLE);
		assertThat(NoticeEvidenceService.status("AVAILABLE", "ACTIVE", "STORED", true)).isEqualTo(Status.BLOCKED);
	}

	// ---- 도우미 ----

	@Autowired
	NoticeBasicSummaryReader basicSummary;

	@Test
	void 기본_요약의_주요_과업은_근거가_모두_공개_가능할_때만_싣고_근거가_없는_과업은_그대로_싣는다() {
		UUID current = revision(opportunity(), 1, "FINALIZED", "NOT_READY");
		UUID doc = document(current, "ntceSpecDocUrl1", "ACTIVE");
		UUID ok = span(doc, "a", "AVAILABLE");
		UUID ok2 = span(doc, "b", "AVAILABLE");
		UUID sourceDeleted = span(doc, "c", "SOURCE_DELETED");
		UUID inDeletedDoc = span(document(current, "ntceSpecDocUrl2", "DELETED"), "d", "AVAILABLE");

		var tasks = java.util.List.of(
			task("근거 모두 공개", ok, ok2),
			task("원문 삭제 근거 포함", ok, sourceDeleted),
			task("삭제 문서 근거", inDeletedDoc),
			task("근거 없음"));

		assertThat(basicSummary.visibleTasks(tasks)).containsExactly("근거 모두 공개", "근거 없음");
		assertThat(basicSummary.visibleTasks(java.util.List.of())).isEmpty();
	}

	private static a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask task(String purpose, UUID... spans) {
		return new a509.sai42.analysis.input.NoticeFixedInputSource.CoreTask(IdGenerator.newId(), purpose, null, null, null,
			java.util.List.of(spans));
	}

	private static EvidenceItem item(PublicEvidence result, UUID evidenceId) {
		return result.items().stream().filter(i -> i.evidenceId().equals(evidenceId)).findFirst().orElseThrow();
	}

	private UUID opportunity() {
		UUID id = IdGenerator.newId();
		String key = "R26EV" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, key, Timestamp.from(T), Timestamp.from(T), key);
		return id;
	}

	private UUID revision(UUID opportunityId, long revisionNo, String revisionStatus, String overall) {
		UUID id = IdGenerator.newId();
		String review = "BLOCKED".equals(overall) ? "REJECTED" : "UNREVIEWED";
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, ?, '000', '근거 테스트', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        CAST(? AS jsonb), ?, 1, 'UNKNOWN', ?, ?)
			""", id, opportunityId, revisionNo, "in-" + id, "cn-" + id,
			"{\"collection_status\":\"SUCCEEDED\",\"extraction_status\":\"NOT_STARTED\",\"normalization_status\":\"NOT_STARTED\",\"review_status\":\"" + review + "\"}",
			overall, revisionStatus, "FINALIZED".equals(revisionStatus) ? Timestamp.from(T) : null);
		return id;
	}

	private UUID document(UUID revisionId, String key, String documentStatus) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name, source_url,
			                      source_refs_json, download_status, extraction_status, document_status, deleted_at)
			VALUES (?, ?, ?, 'SPECIFICATION_ATTACHMENT', '과업지시서.hwp', 'https://www.g2b.go.kr/f', '[]'::jsonb,
			        'PENDING', 'NOT_STARTED', ?, ?)
			""", id, revisionId, key, documentStatus, "DELETED".equals(documentStatus) ? Timestamp.from(T) : null);
		return id;
	}

	private UUID span(UUID documentId, String key, String availability) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO evidence_span (id, document_id, span_key, quote_text, page_no, location_json, content_hash,
			                           availability_status)
			VALUES (?, ?, ?, ?, 3, '{"page": 3}'::jsonb, encode(sha256(convert_to(?, 'UTF8')), 'hex'), ?)
			""", id, documentId, key, "인용 " + key, "인용 " + key, availability);
		return id;
	}
}
