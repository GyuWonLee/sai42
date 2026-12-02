package a509.sai42.integration.ai.parse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;

import org.junit.jupiter.api.Test;

import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Violation;
import a509.sai42.integration.ai.parse.ParsedDocumentLocations.BlockKind;
import a509.sai42.integration.ai.parse.ParsedDocumentLocations.Parsed;
import a509.sai42.integration.ai.parse.ParsedDocumentLocations.TableCell;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 원문 위치 판독 검증. 예시 04는 AI 전달 패키지의 합성 PDF 결과이며, 쪽 없는 위치·표 셀은 예시를 변형한 테스트 자료다
 * (변형 자료의 locationKind 이름은 계약 값이 아니다 — 판독기가 종류 이름에 기대지 않음을 보이기 위한 임의 이름).
 */
class ParsedDocumentLocationsTest {

	private final JsonMapper jsonMapper = JsonMapper.builder().build();

	@Test
	void PDF_블록의_위치_객체를_받은_그대로_두고_쪽_단위와_좌표_설명을_함께_읽는다() throws IOException {
		byte[] raw = fixture("04-result.json");
		JsonNode original = jsonMapper.readTree(raw).get("parsedDocument");

		Parsed parsed = ParsedDocumentLocations.read(verified(raw, DocumentStatus.PARSED), jsonMapper);

		assertThat(parsed.documentStatus()).isEqualTo(DocumentStatus.PARSED);
		assertThat(parsed.textSource()).isEqualTo("PDF_TEXT_LAYER");
		assertThat(parsed.blocks()).hasSize(original.get("blocks").size());
		for (int i = 0; i < parsed.blocks().size(); i++) {
			var block = parsed.blocks().get(i);
			assertThat(block.location()).isEqualTo(original.get("blocks").get(i).get("location"));
			assertThat(block.locationKind()).isEqualTo("PDF_BLOCK");
			assertThat(block.page()).isEqualTo(1);
			assertThat(block.table()).isNull();
		}
		var first = parsed.blocks().getFirst();
		assertThat(first.kind()).isEqualTo(BlockKind.TEXT);
		assertThat(first.location().get("bbox").get(3).doubleValue()).isEqualTo(82.19999694824219);
		assertThat(parsed.units()).singleElement().satisfies(unit -> {
			assertThat(unit.page()).isEqualTo(1);
			assertThat(unit.blockIds()).hasSize(parsed.blocks().size());
		});
		assertThat(parsed.locationSpec()).containsKey("PDF_BLOCK");
	}

	@Test
	void 쪽_없는_위치는_page를_null로_두고_위치_객체와_표_셀_좌표를_손실_없이_읽는다() throws IOException {
		ObjectNode envelope = (ObjectNode) jsonMapper.readTree(fixture("04-result.json"));
		ObjectNode parsedDocument = (ObjectNode) envelope.get("parsedDocument");
		ObjectNode second = (ObjectNode) parsedDocument.get("blocks").get(1);
		second.put("locationKind", "TEST_NO_PAGE_KIND");
		ObjectNode location = second.putObject("location");
		location.put("section", 0);
		location.put("paragraph", 3);
		location.putObject("extra").put("keep", "그대로");
		second.put("kind", "TABLE_CELL");
		String secondId = second.get("blockId").stringValue();
		ObjectNode table = ((ObjectNode) parsedDocument.get("extensions").get("integration").get("blocks"))
			.putObject(secondId).putObject("table");
		table.put("tableId", "t1");
		table.put("row", 2);
		table.put("column", 0);
		table.put("rowSpan", 1);
		table.put("columnSpan", 2);
		table.put("cellParagraph", 2);

		Parsed parsed = ParsedDocumentLocations.read(
			verified(jsonMapper.writeValueAsBytes(envelope), DocumentStatus.PARTIAL), jsonMapper);

		var block = parsed.blocks().get(1);
		assertThat(parsed.documentStatus()).isEqualTo(DocumentStatus.PARTIAL);
		assertThat(block.kind()).isEqualTo(BlockKind.TABLE_CELL);
		assertThat(block.locationKind()).isEqualTo("TEST_NO_PAGE_KIND");
		assertThat(block.page()).isNull();
		assertThat(block.location()).isEqualTo(location);
		assertThat(block.table()).isEqualTo(new TableCell("t1", 2, 0, 1, 2, 2));
		assertThat(parsed.blocks().getFirst().table()).isNull();
	}

	@Test
	void 없는_블록을_가리키는_주석이나_단위_다른_문서의_블록은_거절한다() throws IOException {
		ObjectNode annotated = (ObjectNode) jsonMapper.readTree(fixture("04-result.json"));
		((ObjectNode) annotated.get("parsedDocument").get("extensions").get("integration").get("blocks"))
			.putObject("no-such-block");
		assertThatThrownBy(() -> read(annotated)).isInstanceOf(Violation.class).hasMessageContaining("no-such-block");

		ObjectNode unit = (ObjectNode) jsonMapper.readTree(fixture("04-result.json"));
		((tools.jackson.databind.node.ArrayNode) unit.get("parsedDocument").get("units").get(0).get("blockIds"))
			.add("missing-block");
		assertThatThrownBy(() -> read(unit)).isInstanceOf(Violation.class).hasMessageContaining("missing-block");

		ObjectNode foreign = (ObjectNode) jsonMapper.readTree(fixture("04-result.json"));
		((ObjectNode) foreign.get("parsedDocument").get("blocks").get(0)).put("documentId", "other-document");
		assertThatThrownBy(() -> read(foreign)).isInstanceOf(Violation.class).hasMessageContaining("다른 문서");
	}

	private Parsed read(ObjectNode envelope) {
		return ParsedDocumentLocations.read(verified(jsonMapper.writeValueAsBytes(envelope), DocumentStatus.PARSED),
			jsonMapper);
	}

	/** 판독기는 검증을 통과한 결과만 받는다. 여기서는 위치 판독만 보려고 요약 값을 직접 채운다(지문 검증은 클라이언트 테스트 담당). */
	private static VerifiedResult verified(byte[] raw, DocumentStatus status) {
		return new VerifiedResult(raw, "prs-" + "0".repeat(32), "0".repeat(64), status, "COMPLETE", null, null, null);
	}

	private static byte[] fixture(String name) throws IOException {
		try (InputStream in = ParsedDocumentLocationsTest.class.getResourceAsStream("/ai/parse/" + name)) {
			return in.readAllBytes();
		}
	}
}
