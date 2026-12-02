package a509.sai42.analysis.input;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE3 전체 고정 봉투 v1 교환 벡터(§10, `contracts/be3-envelope/be3-envelope-vectors.json`).
 * 벡터는 Node 독립 참조 구현(JSON.stringify + UTF-16 키 정렬)으로 만들었다. Java 정규화기가 같은 정규형·해시를 내고 거절 사례를 모두 거절하는지 본다.
 * AI canonicalizer도 같은 파일로 대조한다(교환 시험).
 */
class FixedInputEnvelopeVectorsTest {

	static JsonNode vectors;

	@BeforeAll
	static void load() throws Exception {
		try (InputStream in = FixedInputEnvelopeVectorsTest.class.getResourceAsStream("/contracts/be3-envelope/be3-envelope-vectors.json")) {
			vectors = new JsonMapper().readTree(in);
		}
	}

	@Test
	void 범용_정규화_벡터는_참조_구현과_같은_정규형과_해시를_낸다() {
		assertThat(vectors.get("canonicalization").size()).isEqualTo(4);
		for (JsonNode v : vectors.get("canonicalization")) {
			JsonNode input = JcsCanonicalizer.parse(new JsonMapper().writeValueAsString(v.get("input")));
			assertThat(JcsCanonicalizer.canonicalize(input)).as(v.get("id").asString()).isEqualTo(v.get("canonical").asString());
			assertThat(JcsCanonicalizer.sha256(input)).as(v.get("id").asString()).isEqualTo(v.get("sha256").asString());
		}
	}

	@Test
	void 범용_거절_사례는_모두_거절한다() {
		for (JsonNode v : vectors.get("canonicalizationRejected")) {
			String text = v.get("inputText").asString();
			assertThatThrownBy(() -> JcsCanonicalizer.canonicalize(JcsCanonicalizer.parse(text)))
				.as(v.get("id").asString()).isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	void 봉투_벡터는_형식을_통과하고_같은_입력_해시를_낸다() {
		Set<String> hashes = new HashSet<>();
		for (JsonNode v : vectors.get("envelope")) {
			JsonNode input = JcsCanonicalizer.parse(new JsonMapper().writeValueAsString(v.get("input")));
			assertThat(JcsCanonicalizer.canonicalize(input)).as(v.get("id").asString()).isEqualTo(v.get("canonical").asString());
			assertThat(FixedInputEnvelope.inputHash(input)).as(v.get("id").asString()).isEqualTo(v.get("sha256").asString());
			hashes.add(v.get("sha256").asString());
		}
		assertThat(hashes).hasSize(vectors.get("envelope").size());
	}

	@Test
	void 봉투_거절_사례는_형식_검사나_정규화에서_거절한다() {
		assertThat(vectors.get("envelopeRejected").size()).isGreaterThanOrEqualTo(19);
		for (JsonNode v : vectors.get("envelopeRejected")) {
			String text = v.get("inputText").asString();
			assertThatThrownBy(() -> FixedInputEnvelope.inputHash(JcsCanonicalizer.parse(text)))
				.as(v.get("id").asString()).isInstanceOf(IllegalArgumentException.class);
		}
	}

	@Test
	void 키_순서와_입력_공백은_해시에_영향이_없고_값이_바뀌면_해시가_바뀐다() {
		JsonNode e1 = vectors.get("envelope").get(0);
		String pretty = new JsonMapper().writerWithDefaultPrettyPrinter().writeValueAsString(e1.get("input"));
		assertThat(FixedInputEnvelope.inputHash(JcsCanonicalizer.parse(pretty))).isEqualTo(e1.get("sha256").asString());
		String changed = pretty.replace("\"profileVersion\" : 3", "\"profileVersion\" : 4");
		assertThat(changed).isNotEqualTo(pretty);
		assertThat(FixedInputEnvelope.inputHash(JcsCanonicalizer.parse(changed))).isNotEqualTo(e1.get("sha256").asString());
	}

	@Test
	void 과업_근거는_대표와_MERGED_구성원의_013_근거_합집합이다() {
		JsonNode tasks = vectors.get("envelope").get(0).get("input").get("tasks");
		assertThat(tasks.size()).isEqualTo(2);
		// 표본: core-1 = D-4(SYNA 3건) + MERGED D-6(SYNB 6건), core-2 = T-5(SYNB 6건)
		assertThat(tasks.get(0).get("noticeEvidenceIds").size() + tasks.get(1).get("noticeEvidenceIds").size()).isEqualTo(15);
	}
}
