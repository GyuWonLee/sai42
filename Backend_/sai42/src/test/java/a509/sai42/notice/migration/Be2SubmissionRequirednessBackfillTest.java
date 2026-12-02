package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import a509.sai42.common.entity.IdGenerator;

/**
 * V202611072100_02 기존 행 채우기: 바로 앞 버전까지 올린 DB에 106 행을 넣고 이 마이그레이션을 적용한다.
 * 조건 원문 있음 → CONDITIONAL, is_required → MANDATORY, 나머지 → UNKNOWN. 다른 칸은 그대로.
 */
@Testcontainers
class Be2SubmissionRequirednessBackfillTest {

	private static final String BEFORE = "202611071900.01";

	@Container
	static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");

	@Test
	void 기존_제출_서류는_조건_원문과_is_required로_필수_여부를_채운다() throws Exception {
		try (Connection c = connect(); var s = c.createStatement()) {
			s.execute("CREATE ROLE sai42_app NOLOGIN");
		}
		configure().target(BEFORE).load().migrate();

		UUID revision;
		Map<String, UUID> rows = new LinkedHashMap<>();
		try (Connection c = connect()) {
			revision = revision(c);
			rows.put("conditional", submission(c, revision, "s1", true, "공동수급 시"));
			rows.put("mandatory", submission(c, revision, "s2", true, null));
			rows.put("unknown", submission(c, revision, "s3", false, null));
		}

		configure().load().migrate();

		try (Connection c = connect()) {
			assertThat(row(c, rows.get("conditional"))).isEqualTo("CONDITIONAL:true:공동수급 시");
			assertThat(row(c, rows.get("mandatory"))).isEqualTo("MANDATORY:true:-");
			assertThat(row(c, rows.get("unknown"))).isEqualTo("UNKNOWN:false:-");
		}
	}

	private static org.flywaydb.core.api.configuration.FluentConfiguration configure() {
		return Flyway.configure().dataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())
			.locations("classpath:db/migration").group(false).outOfOrder(false);
	}

	private static Connection connect() throws SQLException {
		return DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
	}

	private static String row(Connection c, UUID id) throws SQLException {
		try (var ps = c.prepareStatement("""
			SELECT requiredness || ':' || is_required || ':' || coalesce(required_condition, '-')
			FROM submission_requirements WHERE id = ?
			""")) {
			ps.setObject(1, id);
			try (var rs = ps.executeQuery()) {
				assertThat(rs.next()).isTrue();
				return rs.getString(1);
			}
		}
	}

	private static UUID submission(Connection c, UUID revision, String itemId, boolean required, String condition)
		throws SQLException {
		UUID id = IdGenerator.newId();
		try (var ps = c.prepareStatement("""
			INSERT INTO submission_requirements (id, opportunity_revision_id, item_id, title, is_required, submission_phase,
			    canonical_path, required_condition) VALUES (?, ?, ?, '서류', ?, 'BID', ?, ?)
			""")) {
			ps.setObject(1, id);
			ps.setObject(2, revision);
			ps.setString(3, itemId);
			ps.setBoolean(4, required);
			ps.setString(5, "/" + itemId);
			ps.setString(6, condition);
			ps.executeUpdate();
		}
		return id;
	}

	private static UUID revision(Connection c) throws SQLException {
		UUID opportunity = IdGenerator.newId();
		String key = "R26BF" + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
		try (var ps = c.prepareStatement("""
			INSERT INTO opportunity (id, source_system, notice_no, first_seen_at, last_seen_at, record_status,
			                         opportunity_kind, unit_type, source_record_key, source_unit_key)
			VALUES (?, 'G2B', ?, now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""")) {
			ps.setObject(1, opportunity);
			ps.setString(2, key);
			ps.setString(3, key);
			ps.executeUpdate();
		}
		UUID id = IdGenerator.newId();
		try (var ps = c.prepareStatement("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
			    schema_version, structure_version, input_hash, canonical_hash, canonical_payload, input_source_refs_json,
			    input_components_json, quality_state_json, overall_status, current_transition_seq, history_completeness,
			    revision_status, finalized_at)
			VALUES (?, ?, 1, '000', '채우기', 'test', 'test', ?, ?, '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"test","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"NOT_STARTED","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'UNKNOWN', 'FINALIZED', now())
			""")) {
			ps.setObject(1, id);
			ps.setObject(2, opportunity);
			ps.setString(3, "in-" + id);
			ps.setString(4, "cn-" + id);
			ps.executeUpdate();
		}
		return id;
	}
}
