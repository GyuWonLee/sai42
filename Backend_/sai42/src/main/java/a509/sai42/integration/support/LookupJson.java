package a509.sai42.integration.support;

import java.util.ArrayList;
import java.util.List;

import org.springframework.web.util.DefaultUriBuilderFactory;

import tools.jackson.databind.JsonNode;

/**
 * 공공 API 응답 해석 도구. 공공데이터포털 응답은 항목이 1건이면 배열 대신 객체, 0건이면 빈 문자열로 오기도 한다.
 */
public final class LookupJson {

	private LookupJson() {
	}

	/**
	 * 앞뒤 공백을 지운 문자열. 없거나 비었으면 null.
	 */
	public static String text(JsonNode node, String field) {
		JsonNode value = node == null ? null : node.get(field);
		if (value == null || value.isNull() || value.isContainer()) {
			return null;
		}
		String text = value.asString().strip();
		return text.isEmpty() ? null : text;
	}

	/**
	 * 배열·단일 객체·빈 값 모두 목록으로 바꾼다.
	 */
	public static List<JsonNode> items(JsonNode node) {
		List<JsonNode> items = new ArrayList<>();
		if (node == null || node.isNull() || node.isMissingNode()) {
			return items;
		}
		if (node.isArray()) {
			node.forEach(items::add);
		} else if (node.isObject()) {
			items.add(node);
		}
		return items;
	}

	/**
	 * 인증키처럼 +·/·= 가 든 값을 템플릿 변수로 넘길 때 그대로 한 번만 인코딩하도록 한다(공공데이터포털 Decoding 키).
	 */
	public static DefaultUriBuilderFactory valuesEncodingFactory(String baseUrl) {
		DefaultUriBuilderFactory factory = new DefaultUriBuilderFactory(baseUrl);
		factory.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.VALUES_ONLY);
		return factory;
	}
}
