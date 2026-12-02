package a509.sai42.notice.version;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import a509.sai42.notice.version.NoticeInputComponents.Component;
import a509.sai42.notice.version.NoticeInputComponents.Status;
import tools.jackson.databind.json.JsonMapper;

/**
 * BE2 정규 JSON·input_hash·canonical_hash 고정 벡터. 기대값은 같은 규칙의 독립 구현(Python, 보고서 13-3 예시와 같은 스크립트)으로
 * 계산했다. 실호출 고정 자료 {@code service-notice-list-multiple.json} 첫 공고(원본, 공고번호 변경 없음)를 쓴다.
 */
class NoticeInputHashVectorTest {

	private static final JsonMapper MAPPER = JsonMapper.builder().build();

	@Test
	void 정규_JSON은_키를_UTF8_바이트순으로_정렬하고_LF_NFC로_정규화하며_필수_이스케이프만_한다() {
		Map<String, Object> tricky = new LinkedHashMap<>();
		tricky.put("b", "줄\r\n바꿈\r끝");
		List<Object> array = new ArrayList<>();
		array.add(1);
		array.add("\u0001\"\\/\t");
		tricky.put("a", array);
		tricky.put("가", null);
		tricky.put("é", "é");
		tricky.put("B", true);
		tricky.put("", "");

		assertThat(new String(NoticeCanonicalJson.serialize(tricky), StandardCharsets.UTF_8))
			.isEqualTo("{\"\":\"\",\"B\":true,\"a\":[1,\"\\u0001\\\"\\\\/\\t\"],\"b\":\"줄\\n바꿈\\n끝\",\"é\":\"é\",\"가\":null}");
		assertThat(NoticeCanonicalJson.sha256Hex(tricky))
			.isEqualTo("0bc8eaf4c9eeab53418c1de14524ae0034beab784be0992a3a7f276500734b48");
	}

	@Test
	void 규칙이_없는_소수와_정규화_뒤_겹치는_키는_거절한다() {
		assertThatThrownBy(() -> NoticeCanonicalJson.serialize(Map.of("x", 1.5)))
			.isInstanceOf(IllegalArgumentException.class);
		Map<String, Object> duplicated = new LinkedHashMap<>();
		duplicated.put("é", 1);
		duplicated.put("é", 2);
		assertThatThrownBy(() -> NoticeCanonicalJson.serialize(duplicated)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 실호출_고정_자료_첫_공고의_목록_항목_해시_input_hash_canonical_hash() throws Exception {
		Map<String, Object> item = firstItem();

		String listItem = NoticeInputComponents.listItemSha256(item);
		NoticeInputComponents components = NoticeInputComponents.listItemOnly(NoticeInputComponents.SCHEMA_G2B_SERVC_V1,
			listItem);

		assertThat(listItem).isEqualTo("ef467ceda1bf2c575b697c107f63630d53de52fc0397d50f7b60e1a15da389d1");
		assertThat(components.inputHash()).isEqualTo("92687f9d20529abf39e0292077a84a634ad1630a2b26994a62b6ef84a91ba917");
		NoticeCanonicalPayload canonical = NoticeCanonicalPayload.v1(item, UUID.randomUUID(), 0);
		assertThat(canonical.canonicalHash())
			.isEqualTo("4f4a46afb9a0ea3e5230d64906aa67870b9c2f105457786c8529a582270c6844");
		// 원천 위치(api_call_id·위치)가 달라도 canonical_hash는 같다
		assertThat(NoticeCanonicalPayload.v1(item, UUID.randomUUID(), 7).canonicalHash())
			.isEqualTo(canonical.canonicalHash());
	}

	@Test
	void 저장한_input_components_json으로_input_hash를_다시_계산할_수_있다() throws Exception {
		NoticeInputComponents components = NoticeInputComponents.listItemOnly(NoticeInputComponents.SCHEMA_G2B_SERVC_V1,
			NoticeInputComponents.listItemSha256(firstItem()));
		String stored = MAPPER.writeValueAsString(components.toJson());

		@SuppressWarnings("unchecked")
		Map<String, Object> reread = MAPPER.readValue(stored, Map.class);
		assertThat(NoticeCanonicalJson.sha256Hex(reread)).isEqualTo(components.inputHash());
	}

	@Test
	void 상태와_내용_해시_schema가_모두_input_hash에_들어간다() {
		String sha = "a".repeat(64);
		NoticeInputComponents base = NoticeInputComponents.listItemOnly("s1", sha);

		assertThat(NoticeInputComponents.listItemOnly("s2", sha).inputHash()).isNotEqualTo(base.inputHash());
		assertThat(NoticeInputComponents.listItemOnly("s1", "b".repeat(64)).inputHash()).isNotEqualTo(base.inputHash());
		Map<String, Component> empty = new LinkedHashMap<>(base.components());
		empty.put(NoticeInputComponents.BASIS_AMOUNT, Component.of(Status.EMPTY));
		assertThat(new NoticeInputComponents("s1", empty).inputHash()).isNotEqualTo(base.inputHash());
	}

	@Test
	void 조건_조회_해시는_페이지_응답_순서와_무관하고_같은_내용_중복은_유지한다() {
		Map<String, String> a = Map.of("lmtSno", "1", "lcnsLmtNm", "업종A");
		Map<String, String> b = Map.of("lmtSno", "2", "lcnsLmtNm", "업종B");

		assertThat(NoticeInputComponents.lookupSha256(List.of(a, b)))
			.isEqualTo(NoticeInputComponents.lookupSha256(List.of(b, a)));
		assertThat(NoticeInputComponents.lookupSha256(List.of(a, a, b)))
			.isNotEqualTo(NoticeInputComponents.lookupSha256(List.of(a, b)));
		assertThatThrownBy(() -> NoticeInputComponents.lookupSha256(List.of())).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void 구성_요소는_네_개이고_상태별_해시_규칙을_지킨다() {
		assertThatThrownBy(() -> Component.collected(null)).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> Component.collected("ABC")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new Component(Status.EMPTY, "a".repeat(64))).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new NoticeInputComponents("s1",
			Map.of(NoticeInputComponents.LIST_ITEM, Component.of(Status.NOT_COLLECTED))))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> firstItem() throws Exception {
		try (InputStream in = NoticeInputHashVectorTest.class.getResourceAsStream(
			"/procurement/notice/service-notice-list-multiple.json")) {
			Map<String, Object> root = MAPPER.readValue(in, Map.class);
			Map<String, Object> body = (Map<String, Object>) ((Map<String, Object>) root.get("response")).get("body");
			return ((List<Map<String, Object>>) body.get("items")).getFirst();
		}
	}
}
