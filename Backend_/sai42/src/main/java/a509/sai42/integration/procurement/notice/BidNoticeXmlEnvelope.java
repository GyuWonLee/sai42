package a509.sai42.integration.procurement.notice;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * 나라장터 입찰공고정보서비스 XML 응답 봉투.
 *
 * <p>구조는 공식 참고자료 1.2의 응답 예제(오퍼레이션 7·15·16) 그대로다:
 * {@code response/header/(resultCode, resultMsg)}, {@code response/body/(items/item*, numOfRows, pageNo, totalCount)}.
 * {@code item}의 자식 요소는 이름 → 문자열로 읽고, 빈 요소는 빈 문자열로 둔다(원천 보존).
 * 문서에 빈 결과 예제가 없어 {@code items}가 없거나 비어 있으면 빈 목록으로 읽고, 정상 여부는 totalCount와 함께 클라이언트가 판정한다.
 * 이 형태가 아닌 응답(JSON·HTML·게이트웨이 오류 봉투 등)은 {@link MalformedException}이다.</p>
 *
 * <p>외부 응답이므로 DOCTYPE·외부 엔티티를 막는다.</p>
 */
final class BidNoticeXmlEnvelope {

	final String resultCode;
	final String resultMsg;
	final String totalCount;
	final List<Map<String, String>> items;

	private BidNoticeXmlEnvelope(String resultCode, String resultMsg, String totalCount,
			List<Map<String, String>> items) {
		this.resultCode = resultCode;
		this.resultMsg = resultMsg;
		this.totalCount = totalCount;
		this.items = items;
	}

	static BidNoticeXmlEnvelope parse(String xml) throws MalformedException {
		Document document;
		try {
			document = newBuilder().parse(new InputSource(new StringReader(xml)));
		} catch (SAXException | IOException e) {
			throw new MalformedException("XML로 읽을 수 없습니다.", e);
		}
		Element root = document.getDocumentElement();
		if (root == null || !"response".equals(root.getTagName())) {
			throw new MalformedException("최상위 요소가 response가 아닙니다.", null);
		}
		Element header = child(root, "header");
		if (header == null) {
			throw new MalformedException("response/header가 없습니다.", null);
		}
		String resultCode = text(child(header, "resultCode"));
		String resultMsg = text(child(header, "resultMsg"));
		Element body = child(root, "body");
		String totalCount = body == null ? null : text(child(body, "totalCount"));
		List<Map<String, String>> items = new ArrayList<>();
		Element itemsElement = body == null ? null : child(body, "items");
		if (itemsElement != null) {
			for (Node node = itemsElement.getFirstChild(); node != null; node = node.getNextSibling()) {
				if (node instanceof Element element) {
					if (!"item".equals(element.getTagName())) {
						throw new MalformedException("items 아래에 item이 아닌 요소가 있습니다.", null);
					}
					items.add(fields(element));
				}
			}
		}
		return new BidNoticeXmlEnvelope(resultCode, resultMsg, totalCount, List.copyOf(items));
	}

	boolean hasBody() {
		return totalCount != null;
	}

	private static Map<String, String> fields(Element item) {
		Map<String, String> fields = new LinkedHashMap<>();
		for (Node node = item.getFirstChild(); node != null; node = node.getNextSibling()) {
			if (node instanceof Element element) {
				fields.put(element.getTagName(), element.getTextContent());
			}
		}
		return fields;
	}

	private static Element child(Element parent, String name) {
		for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
			if (node instanceof Element element && name.equals(element.getTagName())) {
				return element;
			}
		}
		return null;
	}

	private static String text(Element element) {
		return element == null ? null : element.getTextContent().strip();
	}

	private static DocumentBuilder newBuilder() throws MalformedException {
		try {
			DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
			factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
			factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
			factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
			factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
			factory.setXIncludeAware(false);
			factory.setExpandEntityReferences(false);
			DocumentBuilder builder = factory.newDocumentBuilder();
			// 파싱 오류를 표준 오류로 출력하지 않는다(원문에 민감값이 섞일 수 있음).
			builder.setErrorHandler(null);
			return builder;
		} catch (ParserConfigurationException e) {
			throw new MalformedException("XML 파서를 준비하지 못했습니다.", e);
		}
	}

	static final class MalformedException extends Exception {

		MalformedException(String message, Throwable cause) {
			super(message, cause);
		}
	}
}
