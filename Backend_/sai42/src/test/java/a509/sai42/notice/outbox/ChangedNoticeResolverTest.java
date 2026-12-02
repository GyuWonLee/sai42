package a509.sai42.notice.outbox;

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
import a509.sai42.notice.outbox.ChangedNoticeResolver.ChangedResource;
import a509.sai42.notice.outbox.ChangedNoticeResolver.SourceVersions;
import a509.sai42.support.IntegrationTest;

/**
 * BE3 접수의 원인 공고 확인: NOTICE_VERSION(id = 003 id, version = revision_no)과 sourceVersions를 실제 003과 대조한다.
 * 불일치는 무시하거나 다른 버전으로 대체하지 않고 거절한다.
 */
@IntegrationTest
class ChangedNoticeResolverTest {

	private static final Instant T = Instant.parse("2026-11-03T18:00:00Z");

	@Autowired
	ChangedNoticeResolver resolver;

	@Autowired
	JdbcTemplate jdbc;

	UUID opportunityId;
	UUID revision1;
	UUID revision2;

	@BeforeEach
	void setUp() {
		opportunityId = opportunity();
		revision1 = revision(opportunityId, 1);
		revision2 = revision(opportunityId, 2);
	}

	@Test
	void 일치하는_003이면_소속_공고를_돌려주고_과거_버전이어도_최신으로_바꾸지_않는다() {
		assertThat(resolver.changedNotice(new ChangedResource("NOTICE_VERSION", revision1, 1L),
			new SourceVersions(revision1, 1L))).isEqualTo(opportunityId);
		assertThat(resolver.changedNotice(new ChangedResource("NOTICE_VERSION", revision2, 2L),
			new SourceVersions(revision2, 2L))).isEqualTo(opportunityId);
		// changedResource.version 생략은 허용(소속·sourceVersions로 검증)
		assertThat(resolver.changedNotice(new ChangedResource("NOTICE_VERSION", revision1, null),
			new SourceVersions(revision1, 1L))).isEqualTo(opportunityId);
	}

	@Test
	void 식별자가_하나라도_다르면_거절한다() {
		assertRejected(new ChangedResource("NOTICE_VERSION", revision1, 1L), new SourceVersions(revision2, 1L),
			CommonErrorCode.INVALID_REQUEST);
		assertRejected(new ChangedResource("NOTICE_VERSION", revision1, 1L), new SourceVersions(revision1, 2L),
			CommonErrorCode.INVALID_REQUEST);
		assertRejected(new ChangedResource("NOTICE_VERSION", revision1, 2L), new SourceVersions(revision1, 1L),
			CommonErrorCode.INVALID_REQUEST);
		assertRejected(new ChangedResource("NOTICE_VERSION", revision1, 1L), new SourceVersions(null, 1L),
			CommonErrorCode.INVALID_REQUEST);
		assertRejected(new ChangedResource("COMPANY_PROFILE", revision1, 1L), new SourceVersions(revision1, 1L),
			CommonErrorCode.INVALID_REQUEST);
	}

	@Test
	void 없는_003은_404다() {
		UUID missing = IdGenerator.newId();
		assertRejected(new ChangedResource("NOTICE_VERSION", missing, 1L), new SourceVersions(missing, 1L),
			CommonErrorCode.RESOURCE_NOT_FOUND);
	}

	private void assertRejected(ChangedResource resource, SourceVersions versions, CommonErrorCode code) {
		assertThatThrownBy(() -> resolver.changedNotice(resource, versions)).isInstanceOf(BusinessException.class)
			.extracting(e -> ((BusinessException) e).getErrorCode()).isEqualTo(code);
	}

	private UUID opportunity() {
		UUID id = IdGenerator.newId();
		String noticeNo = "R26CNR" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, noticeNo, Timestamp.from(T), Timestamp.from(T), noticeNo);
		return id;
	}

	private UUID revision(UUID opportunity, long no) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version, structure_version,
			    input_hash, canonical_hash, canonical_payload, input_source_refs_json, input_components_json, quality_state_json, overall_status,
			    current_transition_seq, history_completeness, revision_status)
			VALUES (?, ?, ?, '테스트', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb, '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"RUNNING","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", id, opportunity, no, "in-" + id, "cn-" + id);
		return id;
	}
}
