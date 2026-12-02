package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.analysis.api.AnalysisNoticeSource;
import a509.sai42.analysis.api.AnalysisNoticeSource.Condition;
import a509.sai42.analysis.api.AnalysisNoticeSource.DetailMetadata;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.support.IntegrationTest;

/** DB-10 1단계: BE3 분석 조회 공고 포트의 BE2 구현. 고정 버전 기준, 신청 단위는 부모 공고 버전의 요구를 따른다. */
@IntegrationTest
class AnalysisNoticeAdapterTest {

	private static final Instant T = Instant.parse("2026-11-06T05:00:00Z");

	@Autowired
	AnalysisNoticeSource source;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 빈으로_등록되어_분석_조회가_500을_내지_않는다() {
		assertThat(source).isInstanceOf(AnalysisNoticeAdapter.class);
	}

	@Test
	void 공고와_신청_단위의_상태를_찾고_없는_id는_빠진다() {
		UUID notice = opportunity("ANNOUNCEMENT", "ACTIVE");
		UUID cancelled = opportunity("ANNOUNCEMENT", "CANCELLED");
		UUID unit = opportunity("APPLICATION_UNIT", "ACTIVE");
		UUID missing = IdGenerator.newId();

		Map<UUID, AnalysisNoticeSource.Notice> found = source.findNotices(Set.of(notice, cancelled, unit, missing));

		assertThat(found).containsOnlyKeys(notice, cancelled, unit);
		assertThat(found.get(cancelled).recordStatus()).isEqualTo("CANCELLED");
		assertThat(source.findNotices(Set.of())).isEmpty();
	}

	@Test
	void 신청_단위_고정_버전은_부모_공고_버전의_자격_조건과_제출_서류를_돌려준다() {
		UUID notice = opportunity("ANNOUNCEMENT", "ACTIVE");
		UUID parentRev = revision(notice, null);
		UUID unit = opportunity("APPLICATION_UNIT", "ACTIVE");
		UUID unitRev = revision(unit, parentRev);
		UUID categorized = rule(parentRev, "r1", "○ 유사 실적", "- 최근 3년 3억 이상",
			"{\"ruleType\":\"PROJECT_EXPERIENCE\",\"referenceTime\":\"BID_PARTICIPATION_REGISTRATION\"}");
		UUID plain = rule(parentRev, "r2", "지역 제한", null, null);
		UUID document = submission(parentRev, "s1", "○ 사업수행실적증명서");
		UUID optional = submission(parentRev, "s2", "소기업확인서", false, "OPTIONAL", "소기업인 경우");
		UUID unknown = submission(parentRev, "s3", "참고 서류", false, "UNKNOWN", null);

		DetailMetadata detail = source.detail(unit, unitRev);

		Condition first = detail.conditions().get(categorized);
		assertThat(first.category()).isEqualTo("PROJECT_EXPERIENCE");
		assertThat(first.requirement()).isEqualTo("유사 실적 — 최근 3년 3억 이상");
		assertThat(first.referenceDateType()).isEqualTo("BID_PARTICIPATION_REGISTRATION");
		assertThat(first.noticeEvidence()).isNull();
		assertThat(first.noticeEvidenceReadable()).isFalse();
		assertThat(first.suggestedAction()).isNull();
		Condition second = detail.conditions().get(plain);
		assertThat(second.category()).isEqualTo("CONDITION");
		assertThat(second.requirement()).isEqualTo("지역 제한");
		assertThat(second.referenceDateType()).isNull();
		assertThat(detail.submissionItems()).hasSize(3);
		assertThat(detail.submissionItems().get(0)).containsEntry("submissionItemId", document)
			.containsEntry("name", "사업수행실적증명서").containsEntry("required", true)
			.containsEntry("requiredness", "MANDATORY").containsEntry("requiredCondition", null);
		assertThat(detail.submissionItems().get(1)).containsEntry("submissionItemId", optional)
			.containsEntry("required", false).containsEntry("requiredness", "OPTIONAL")
			.containsEntry("requiredCondition", "소기업인 경우");
		assertThat(detail.submissionItems().get(2)).containsEntry("submissionItemId", unknown)
			.containsEntry("required", false).containsEntry("requiredness", "UNKNOWN");
		assertThat(detail.representativeReferenceDate()).isNull();
	}

	@Test
	void 다른_공고의_버전이면_404() {
		UUID notice = opportunity("ANNOUNCEMENT", "ACTIVE");
		UUID other = opportunity("ANNOUNCEMENT", "ACTIVE");
		UUID rev = revision(other, null);

		assertThatThrownBy(() -> source.detail(notice, rev)).isInstanceOf(BusinessException.class);
	}

	private UUID opportunity(String unitType, String recordStatus) {
		UUID id = IdGenerator.newId();
		String key = "R26AN" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, ?, 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), recordStatus, unitType, key,
			"APPLICATION_UNIT".equals(unitType) ? "1" : "");
		return id;
	}

	private UUID revision(UUID opportunity, UUID parent) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, parent_opportunity_revision_id, revision_no,
			    source_notice_order, notice_title, schema_version, structure_version, input_hash, canonical_hash,
			    canonical_payload, input_source_refs_json, input_components_json, quality_state_json, overall_status,
			    current_transition_seq, history_completeness, revision_status, finalized_at)
			VALUES (?, ?, ?, 1, '000', '분석 공고', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', ?)
			""", id, opportunity, parent, "in-" + id, "cn-" + id, Timestamp.from(T));
		return id;
	}

	private UUID rule(UUID revision, String itemId, String title, String description, String predicate) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO eligibility_rule (id, opportunity_revision_id, item_id, rule_kind, rule_order, title, description,
			    predicate_json, application_scope, is_mandatory, review_required, canonical_path, subject_role)
			VALUES (?, ?, ?, 'CONDITION', 0, ?, ?, CAST(? AS jsonb), 'ALL', true, false, ?, 'ANY')
			""", id, revision, itemId, title, description, predicate, "/eligibilityTree/" + itemId);
		return id;
	}

	private UUID submission(UUID revision, String itemId, String title) {
		return submission(revision, itemId, title, true, "MANDATORY", null);
	}

	private UUID submission(UUID revision, String itemId, String title, boolean required, String requiredness,
		String condition) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO submission_requirements (id, opportunity_revision_id, item_id, title, is_required, requiredness,
			    required_condition, submission_phase, canonical_path)
			VALUES (?, ?, ?, ?, ?, ?, ?, 'BID_SUBMISSION', ?)
			""", id, revision, itemId, title, required, requiredness, condition, "/submissionDocuments/" + itemId);
		return id;
	}
}
