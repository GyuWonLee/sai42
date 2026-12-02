package a509.sai42.notice.structuring;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import a509.sai42.integration.ai.parse.JsonCanonicalization;

/** R 봉인 해시 v1(매핑표 4장) — 4.1 JCS 벡터(Node.js 계산값)와 BE2 JCS가 같은지. */
class ResultSetSealHashTest {

	@Test
	void 매핑표_JCS_벡터_V1_V2_V3과_같은_SHA256을_만든다() {
		Map<String, Object> v1 = new LinkedHashMap<>();
		v1.put("title", "공고명 \"AI\" 챗봇\r\n2줄");
		v1.put("nfc", "한");
		v1.put("nfd", "한");
		v1.put("tab", "a\tb");
		v1.put("slash", "경로/구분");
		v1.put("emoji", "😀");
		assertThat(JsonCanonicalization.sha256Hex(v1))
			.isEqualTo("4a76a68d014ed34b9a19f8229ff861cf19e5739397e15fc9ea7bd05987cb2cb4");

		Map<String, Object> v2 = new LinkedHashMap<>();
		v2.put("a", 0.1);
		v2.put("b", 1.50);
		v2.put("c", 100);
		v2.put("d", -0.0);
		v2.put("e", 1e21);
		v2.put("f", 0.000001);
		v2.put("g", 1e-7);
		v2.put("h", 4.5e15);
		v2.put("i", 12345.678);
		assertThat(JsonCanonicalization.sha256Hex(v2))
			.isEqualTo("ed3b7705762a533cc300f912af65a6251d5e5dd4e7cb1a10093f6d2b9b86130b");

		Map<String, Object> b = new LinkedHashMap<>();
		b.put("id", "b");
		b.put("v", null);
		List<Object> items = new ArrayList<>();
		items.add(b);
		items.add(Map.of("id", "a"));
		items.add(List.of());
		Map<String, Object> v3 = new LinkedHashMap<>();
		v3.put("items", items);
		v3.put("order", List.of(3, 1, 2));
		v3.put("empty", Map.of());
		v3.put("z", true);
		v3.put("A", false);
		assertThat(JsonCanonicalization.sha256Hex(v3))
			.isEqualTo("b7985e06bf6e198d9068cc1271ad75702f7f39a0e0c294a00c7f4ed0d876949b");
	}

	@Test
	void 표별_봉인_칸은_고정이라_빠진_칸과_명시한_null이_같은_해시다() {
		var spec = new NoticeResultSetStore.SetSpec("AI_STRUCTURING", "v", "s", Map.of(), "r", "c");
		Map<String, Object> omitted = new LinkedHashMap<>();
		omitted.put("id", java.util.UUID.randomUUID());
		omitted.put("parent_criterion_id", null);
		omitted.put("item_id", "E-1/a");
		omitted.put("title", "기술평가");
		Map<String, Object> explicit = new LinkedHashMap<>(omitted);
		explicit.put("evaluation_stage", null);
		explicit.put("scoring_method_text", null);
		explicit.put("is_disqualifying", null);

		String a = ResultSetSealHash.compute(spec, List.of(), List.of(), List.of(), List.of(), List.of(omitted), List.of(), List.of());
		String b = ResultSetSealHash.compute(spec, List.of(), List.of(), List.of(), List.of(), List.of(explicit), List.of(), List.of());

		assertThat(a).isEqualTo(b);
		Map<String, Object> unknown = new LinkedHashMap<>(omitted);
		unknown.put("weight", 3);
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> ResultSetSealHash.compute(spec, List.of(), List.of(), List.of(),
			List.of(), List.of(unknown), List.of(), List.of())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("weight");
	}
}
