package a509.sai42.user.policy;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 약관 1.0 원문 등록(V202611110900_01): 4종이 고정 ID로 들어가고, 필수 여부·시행 시각·해시가 맞으며 본문에 화면용 표시나 CR이
 * 남지 않는다.
 */
@IntegrationTest
class PolicyDocumentSeedTest {

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 약관_1_0_네_종류가_시행_시각과_필수_여부대로_들어간다() {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT id::text AS id, policy_type, version, title, is_required, effective_at, retired_at,
			       content_hash = encode(sha256(convert_to(content, 'UTF8')), 'hex') AS hash_matches,
			       position(chr(13) IN content) = 0 AS no_cr,
			       position('- [ ]' IN content) = 0 AND position('{{' IN content) = 0 AS no_marker,
			       left(content, 2) = '# ' AS starts_with_title
			FROM policy_document_versions
			WHERE id::text LIKE 'a5090000-2026-4111-8000-00000000000%'
			ORDER BY id
			""");

		assertThat(rows).extracting(row -> row.get("policy_type"))
			.containsExactly("TERMS", "PRIVACY", "COMPANY_DATA_AI", "EMAIL_NOTIFICATION");
		assertThat(rows).extracting(row -> row.get("is_required")).containsExactly(true, true, true, false);
		assertThat(rows).allSatisfy(row -> {
			assertThat(row.get("version")).isEqualTo("1.0");
			assertThat(((java.sql.Timestamp)row.get("effective_at")).toInstant())
				.isEqualTo(Instant.parse("2026-11-10T15:00:00Z"));
			assertThat(row.get("retired_at")).isNull();
			assertThat(row).containsEntry("hash_matches", true).containsEntry("no_cr", true)
				.containsEntry("no_marker", true).containsEntry("starts_with_title", true);
		});
		assertThat(rows).extracting(row -> row.get("title")).containsExactly("서비스 이용약관",
			"개인정보 수집·이용 동의", "기업정보 활용 및 AI 분석 안내", "알림 메일 수신 동의");
	}
}
