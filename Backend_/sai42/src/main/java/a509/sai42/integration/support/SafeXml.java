package a509.sai42.integration.support;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * XML 응답 원천(NTIS·KIPRIS)용 파서. DTD·외부 엔티티를 막고(XXE 방지), 글자 인코딩은 XML 선언을 따른다
 * (응답 Content-Type에 charset이 없어도 한글이 깨지지 않게 바이트로 읽는다).
 */
public final class SafeXml {

	private SafeXml() {
	}

	public static Document parse(byte[] xml) {
		try {
			DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
			factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
			factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
			factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
			factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
			factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
			factory.setXIncludeAware(false);
			factory.setExpandEntityReferences(false);
			return factory.newDocumentBuilder()
				.parse(new InputSource(new ByteArrayInputStream(xml == null ? new byte[0] : xml)));
		} catch (ParserConfigurationException | SAXException | IOException e) {
			throw new IllegalStateException("응답 XML을 읽지 못했습니다.", e);
		}
	}

	/**
	 * 하위 첫 요소의 글자(앞뒤 공백 제거). 없거나 비었으면 null.
	 */
	public static String text(Element parent, String tag) {
		NodeList nodes = parent.getElementsByTagName(tag);
		if (nodes.getLength() == 0) {
			return null;
		}
		String text = nodes.item(0).getTextContent().strip();
		return text.isEmpty() ? null : text;
	}

	/**
	 * 기관처럼 {@code <Tag><Name>…</Name></Tag>} 형태면 Name, 아니면 글자 그대로. 없으면 null.
	 */
	public static String name(Element parent, String tag) {
		NodeList nodes = parent.getElementsByTagName(tag);
		if (nodes.getLength() == 0) {
			return null;
		}
		Node node = nodes.item(0);
		if (node instanceof Element element) {
			String named = text(element, "Name");
			if (named != null) {
				return named;
			}
		}
		String text = node.getTextContent().strip();
		return text.isEmpty() ? null : text;
	}

	/**
	 * 하위 첫 요소. 없으면 null.
	 */
	public static Element first(Element parent, String tag) {
		NodeList nodes = parent.getElementsByTagName(tag);
		return nodes.getLength() == 0 ? null : (Element) nodes.item(0);
	}
}
