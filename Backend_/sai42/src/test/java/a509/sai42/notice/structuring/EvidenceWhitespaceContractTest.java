package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.Objects;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * AI 근거 후보 공백 기준({@code be2-009-btrim-1}, AI 11-10)이 BE2 009 저장 기준과 같은지 실제 PostgreSQL로 대조한다.
 *
 * <p>BE2는 파싱 저장 함수와 {@code evidence_span} 제약에서 {@code btrim(text) = ''}인 블록을 009로 저장하지 않는다(인자 없는 btrim은
 * U+0020만 지움). 009 {@code content_hash}는 {@code sha256(convert_to(text, 'UTF8'))} 소문자 hex라 AI {@code quoteSha256}와 같아야 한다.</p>
 */
@IntegrationTest
class EvidenceWhitespaceContractTest {

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void AI_공백_벡터_12종이_009_저장_여부와_해시에서_PostgreSQL과_같다() throws Exception {
		JsonNode vectors;
		try (InputStream in = Objects.requireNonNull(
			getClass().getResourceAsStream("/contracts/ai-structuring-v2/whitespace-vectors.json"))) {
			vectors = JsonMapper.builder().build().readTree(in);
		}
		assertThat(vectors.path("policyVersion").asString()).isEqualTo("be2-009-btrim-1");
		assertThat(vectors.path("cases").size()).isEqualTo(12);
		for (JsonNode c : vectors.path("cases")) {
			String id = c.path("id").asString();
			String text = c.path("text").isNull() ? null : c.path("text").asString();
			// 저장 함수와 같은 조건: btrim(coalesce(text, '')) = '' 이면 009로 저장하지 않는다
			Boolean storable = jdbc.queryForObject("SELECT btrim(coalesce(CAST(? AS text), '')) <> ''", Boolean.class, text);
			assertThat(storable).as(id).isEqualTo(c.path("expectedStorable").asBoolean());
			if (text != null) {
				String hash = jdbc.queryForObject("SELECT encode(sha256(convert_to(CAST(? AS text), 'UTF8')), 'hex')", String.class,
					text);
				assertThat(hash).as(id).isEqualTo(c.path("sha256").asString());
			}
		}
	}
}
