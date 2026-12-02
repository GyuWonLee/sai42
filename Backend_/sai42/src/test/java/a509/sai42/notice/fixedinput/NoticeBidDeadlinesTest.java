package a509.sai42.notice.fixedinput;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.notice.fixedinput.NoticeBidDeadlines.Deadlines;
import a509.sai42.support.IntegrationTest;

/** 고정 입력용 입찰 마감·등록 마감 읽기(BE3 인증 판정 기준일). */
@IntegrationTest
class NoticeBidDeadlinesTest {

	private static final Instant T = Instant.parse("2026-11-01T00:00:00Z");
	private static final Instant CLOSE = Instant.parse("2026-11-17T01:00:00Z");
	private static final Instant REGISTRATION = Instant.parse("2026-11-16T09:00:00Z");

	@Autowired
	NoticeBidDeadlines deadlines;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 공고_버전의_입찰_마감과_등록_마감을_읽고_해석_실패나_없는_값은_null이다() {
		UUID both = revision(opportunity("ANNOUNCEMENT"), null);
		deadline(both, "bidClseDt", "APPLICATION", CLOSE, "SUCCEEDED");
		deadline(both, "bidQlfctRgstDt", "REGISTRATION", REGISTRATION, "SUCCEEDED");
		deadline(both, "opengDt", "OTHER", Instant.parse("2026-11-17T02:00:00Z"), "SUCCEEDED");
		assertThat(deadlines.read(both)).contains(new Deadlines(CLOSE, REGISTRATION, null, null));

		// 등록 마감 저장 전 버전, 원문 해석 실패
		UUID old = revision(opportunity("ANNOUNCEMENT"), null);
		deadline(old, "bidClseDt", "APPLICATION", null, "FAILED");
		assertThat(deadlines.read(old)).contains(new Deadlines(null, null, null, null));

		assertThat(deadlines.read(UUID.randomUUID())).isEmpty();
	}

	@Test
	void 신청_단위_버전은_부모_공고_버전의_일정을_쓴다() {
		UUID parent = revision(opportunity("ANNOUNCEMENT"), null);
		deadline(parent, "bidClseDt", "APPLICATION", CLOSE, "SUCCEEDED");
		deadline(parent, "bidQlfctRgstDt", "REGISTRATION", REGISTRATION, "SUCCEEDED");
		UUID unit = revision(opportunity("APPLICATION_UNIT"), parent);

		assertThat(deadlines.read(unit)).contains(new Deadlines(CLOSE, REGISTRATION, null, null));
	}

	@Test
	void 게시일은_버전에_고정한_값이고_최초_게시일은_같은_공고_000_차수_버전_값이다() {
		// BE3 11-11: 이 차수 게시일(bidNtceDt) + 최초 게시일(000 차수). 버전에 고정해 원문 보관 만료와 관계없다(리뷰)
		Instant first = Instant.parse("2026-10-27T10:34:00Z");
		Instant corrected = Instant.parse("2026-11-09T06:47:00Z");
		UUID notice = opportunity("ANNOUNCEMENT");
		UUID original = revision(notice, null, 1, "000", first);
		UUID correction = revision(notice, null, 2, "001", corrected);

		assertThat(deadlines.read(original)).contains(new Deadlines(null, null, first, first));
		assertThat(deadlines.read(correction)).contains(new Deadlines(null, null, corrected, first));
		// 신청 단위는 부모 공고 버전 기준
		UUID unit = revision(opportunity("APPLICATION_UNIT"), correction);
		assertThat(deadlines.read(unit)).contains(new Deadlines(null, null, corrected, first));

		// 000 차수 버전을 수집하지 못한 정정 공고: 최초 게시일은 null(BE3 판정 불가)
		UUID onlyCorrection = revision(opportunity("ANNOUNCEMENT"), null, 1, "001", corrected);
		assertThat(deadlines.read(onlyCorrection)).contains(new Deadlines(null, null, corrected, null));
	}

	private void deadline(UUID revision, String key, String type, Instant endsAt, String status) {
		jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    ends_at, timezone_name, schedule_raw, interpretation_status)
			VALUES (?, ?, ?, ?, ?, ?, 'Asia/Seoul', ?, ?)
			""", IdGenerator.newId(), revision, "schedule/" + key, key, type, endsAt == null ? null : Timestamp.from(endsAt),
			endsAt == null ? "2026/11/17 10시" : endsAt.toString(), status);
	}

	private UUID opportunity(String unitType) {
		UUID id = IdGenerator.newId();
		String key = "R26DL" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', ?, ?, ?)
			""", id, key, Timestamp.from(T), Timestamp.from(T), unitType, key,
			"APPLICATION_UNIT".equals(unitType) ? "DEFAULT" : "");
		return id;
	}

	private UUID revision(UUID opportunityId, UUID parent) {
		return revision(opportunityId, parent, 1, "000", null);
	}

	private UUID revision(UUID opportunityId, UUID parent, int revisionNo, String order, Instant published) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at, parent_opportunity_revision_id, notice_published_at)
			VALUES (?, ?, ?, ?, '마감일 시험', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT', NULL, ?, ?)
			""", id, opportunityId, revisionNo, order, "in-" + id, "cn-" + id, parent,
			published == null ? null : Timestamp.from(published));
		return id;
	}
}
