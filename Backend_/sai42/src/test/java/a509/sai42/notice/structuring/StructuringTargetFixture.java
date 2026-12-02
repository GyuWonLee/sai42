package a509.sai42.notice.structuring;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;

/**
 * 구조화 실행기 전체 모드 대상 조건(서비스 범위 안 + 대표 제출 마감 전, 11-14)을 시험 공고 버전에 붙인다.
 */
final class StructuringTargetFixture {

	private StructuringTargetFixture() {
	}

	/** 그 버전의 서비스 범위 분류(124). 이미 있으면 그대로 둔다. */
	static void classify(JdbcTemplate jdbc, UUID revisionId, String scopeStatus) {
		jdbc.update("""
			INSERT INTO opportunity_classifications(id, opportunity_revision_id, scope_status, business_field_codes_json,
			    classification_reason, basis_refs_json, rules_version, canonical_path)
			VALUES (?, ?, ?, '[]'::jsonb, 'test', '[]'::jsonb, 'scope-rules/v1+tech-fields/V202611031500_02', '/classification')
			ON CONFLICT (opportunity_revision_id) DO NOTHING""", IdGenerator.newId(), revisionId, scopeStatus);
	}

	/** notice-deadline/v1 필수 입찰 마감 1건. {@code endsAt}이 null이면 시각을 읽지 못한(FAILED) 마감. */
	static void deadline(JdbcTemplate jdbc, UUID revisionId, Instant endsAt) {
		jdbc.update("""
			INSERT INTO opportunity_deadlines (id, opportunity_revision_id, item_id, source_schedule_key, schedule_type,
			    ends_at, timezone_name, is_required, requirement_policy_version, source_field, canonical_path,
			    schedule_raw, interpretation_status)
			VALUES (?, ?, 'schedule/BID_CLOSE', 'bidClseDt', 'APPLICATION', ?, 'Asia/Seoul', true,
			        'notice-deadline/v1', '/bidClseDt', '/schedule/BID_CLOSE', '2026-12-01 10:00:00', ?)
			""", IdGenerator.newId(), revisionId, endsAt == null ? null : Timestamp.from(endsAt),
			endsAt == null ? "FAILED" : "SUCCEEDED");
	}

	/** 전체 모드 대상이 되도록: 범위 안 + 마감 {@code endsAt}. */
	static void eligible(JdbcTemplate jdbc, UUID revisionId, Instant endsAt) {
		classify(jdbc, revisionId, "IN_SERVICE_SCOPE");
		deadline(jdbc, revisionId, endsAt);
	}
}
