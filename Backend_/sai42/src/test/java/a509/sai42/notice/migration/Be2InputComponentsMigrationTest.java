package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.support.IntegrationTest;

/**
 * V202611041000_02(003 input_components_json, ERD 2026-11-04)의 DB 구조 검사를 실제 PostgreSQL로 확인한다.
 */
@IntegrationTest
class Be2InputComponentsMigrationTest {

	private static final String SHA = "0123456789abcdef".repeat(4);

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 네_구성_요소와_상태별_해시_null_규칙을_지키고_schema가_같으면_저장된다() {
		insert("v1", components("v1", "{\"status\":\"COLLECTED\",\"content_sha256\":\"" + SHA + "\"}",
			"{\"status\":\"EMPTY\",\"content_sha256\":null}", "{\"status\":\"FAILED\",\"content_sha256\":null}",
			"{\"status\":\"NOT_COLLECTED\",\"content_sha256\":null}"));
	}

	@Test
	void 추가_키는_ERD가_정하지_않아_거절하지_않는다() {
		insert("v1", "{\"schema\":\"v1\",\"extra\":1,\"components\":{"
			+ "\"list_item\":{\"status\":\"COLLECTED\",\"content_sha256\":\"" + SHA + "\",\"note\":\"x\"},"
			+ "\"basis_amount\":{\"status\":\"EMPTY\",\"content_sha256\":null},"
			+ "\"license_limit\":{\"status\":\"EMPTY\",\"content_sha256\":null},"
			+ "\"participation_region\":{\"status\":\"EMPTY\",\"content_sha256\":null},\"other\":{}}}");
	}

	@ParameterizedTest
	@ValueSource(strings = {
		// COLLECTED인데 해시 없음·null·대문자·길이 다름
		"{\"status\":\"COLLECTED\",\"content_sha256\":null}",
		"{\"status\":\"COLLECTED\"}",
		"{\"status\":\"COLLECTED\",\"content_sha256\":\"0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF\"}",
		"{\"status\":\"COLLECTED\",\"content_sha256\":\"abc\"}",
		// 나머지 상태인데 해시 있음·문자열 "null"·키 없음
		"{\"status\":\"EMPTY\",\"content_sha256\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\"}",
		"{\"status\":\"NOT_COLLECTED\",\"content_sha256\":\"null\"}",
		"{\"status\":\"FAILED\"}",
		// 모르는 상태·문자열 아닌 상태·객체 아님
		"{\"status\":\"NOT_APPLICABLE\",\"content_sha256\":null}",
		"{\"status\":1,\"content_sha256\":null}",
		"\"COLLECTED\""
	})
	void 구성_요소_규칙을_어기면_거절한다(String listItem) {
		String doc = components("v1", listItem, "{\"status\":\"EMPTY\",\"content_sha256\":null}",
			"{\"status\":\"EMPTY\",\"content_sha256\":null}", "{\"status\":\"EMPTY\",\"content_sha256\":null}");

		assertThatThrownBy(() -> insert("v1", doc)).isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 구성_요소_누락_schema_불일치_schema_없음_객체_아님은_거절한다() {
		String empty = "{\"status\":\"EMPTY\",\"content_sha256\":null}";
		assertThatThrownBy(() -> insert("v1", "{\"schema\":\"v1\",\"components\":{\"list_item\":" + empty
			+ ",\"basis_amount\":" + empty + ",\"license_limit\":" + empty + "}}"))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> insert("v1", components("v2", empty, empty, empty, empty)))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> insert("v1", "{\"components\":{}}")).isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> insert("v1", "[]")).isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> insert("v1", null)).isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 컬럼은_NOT_NULL_jsonb다() {
		assertThat(jdbc.queryForObject("""
			SELECT data_type || ':' || is_nullable FROM information_schema.columns
			WHERE table_name = 'opportunity_revision' AND column_name = 'input_components_json'
			""", String.class)).isEqualTo("jsonb:NO");
	}

	private static String components(String schema, String listItem, String basis, String license, String region) {
		return "{\"schema\":\"" + schema + "\",\"components\":{\"list_item\":" + listItem + ",\"basis_amount\":" + basis
			+ ",\"license_limit\":" + license + ",\"participation_region\":" + region + "}}";
	}

	private void insert(String schemaVersion, String components) {
		Instant t = Instant.parse("2026-11-04T00:00:00Z");
		UUID opportunityId = IdGenerator.newId();
		String noticeNo = "R26ICM" + UUID.randomUUID().toString().substring(0, 8);
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, ?, ?, 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", opportunityId, noticeNo, Timestamp.from(t), Timestamp.from(t), noticeNo);
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version,
			    structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status)
			VALUES (?, ?, 1, '테스트', ?, 'test', ?, 'cn', '{}'::jsonb, '[]'::jsonb, ?::jsonb,
			        '{"collection_status":"RUNNING","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'DRAFT')
			""", IdGenerator.newId(), opportunityId, schemaVersion, "in-" + UUID.randomUUID(), components);
	}
}
