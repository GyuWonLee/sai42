package a509.sai42.integration.ai.parse;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentStatus;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.VerifiedResult;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Violation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 검증된 결과 봉투({@link VerifiedResult#rawBody()})에서 블록별 원문 위치를 읽는다(순수 함수, 저장하지 않음).
 *
 * <ul>
 *   <li>{@code locationKind}는 AI 스키마상 열린 문자열이고 {@code location}은 열린 객체다. 계약에 정해진 종류 이름은 없으므로
 *       종류별로 해석하거나 필드를 고르지 않고 <b>받은 객체를 그대로</b> 둔다(PDF 페이지·블록·bbox, HWPX/DOCX 구역·문단 모두 손실 없음).</li>
 *   <li>{@code page}는 {@code location.page}가 정수일 때만 채우고, 없으면 null(쪽 없는 위치 — HWPX/DOCX 등)이다.</li>
 *   <li>표 셀은 {@code extensions.integration.blocks[blockId].table}에서 읽는다(HWPX {@code cellParagraph} 포함).</li>
 *   <li>{@code extensions.parseApi.locationSpec}(종류별 좌표 설명)은 있으면 그대로 옮긴다.</li>
 *   <li>블록·단위·주석이 서로 맞지 않으면(다른 문서 블록, 없는 blockId 참조, 중복 blockId) {@link Violation}으로 거절한다.</li>
 * </ul>
 *
 * <p>저장 위치(결과·블록·위치 행)는 ERD 합의 전이라 정하지 않는다. 원본 보존은 여전히 {@code rawBody}가 기준이다.</p>
 */
public final class ParsedDocumentLocations {

	private ParsedDocumentLocations() {
	}

	public static Parsed read(VerifiedResult result, JsonMapper jsonMapper) {
		Objects.requireNonNull(result, "result");
		JsonNode envelope;
		try {
			envelope = jsonMapper.readTree(result.rawBody());
		} catch (RuntimeException e) {
			throw new Violation("결과 봉투를 JSON으로 읽지 못했습니다.");
		}
		JsonNode parsed = object(envelope.get("parsedDocument"), "parsedDocument");
		String documentId = text(parsed.get("documentId"), "parsedDocument.documentId");
		JsonNode integration = object(object(parsed.get("extensions"), "extensions").get("integration"),
			"extensions.integration");
		JsonNode annotations = object(integration.get("blocks"), "extensions.integration.blocks");

		List<Block> blocks = new ArrayList<>();
		Set<String> blockIds = new HashSet<>();
		for (JsonNode node : array(parsed.get("blocks"), "parsedDocument.blocks")) {
			String blockId = text(node.get("blockId"), "blocks[].blockId");
			if (!blockIds.add(blockId)) {
				throw new Violation("blockId가 중복됩니다: " + blockId);
			}
			if (!documentId.equals(text(node.get("documentId"), "blocks[].documentId"))) {
				throw new Violation("다른 문서의 블록이 있습니다: " + blockId);
			}
			JsonNode location = object(node.get("location"), "blocks[].location");
			JsonNode page = location.get("page");
			blocks.add(new Block(blockId, integer(node.get("order"), "blocks[].order"),
				BlockKind.of(text(node.get("kind"), "blocks[].kind")),
				text(node.get("locationKind"), "blocks[].locationKind"), location.deepCopy(),
				page != null && page.isIntegralNumber() ? page.intValue() : null,
				tableCell(annotations.get(blockId))));
		}
		for (String annotated : annotations.propertyNames()) {
			if (!blockIds.contains(annotated)) {
				throw new Violation("없는 블록에 대한 주석입니다: " + annotated);
			}
		}

		List<Unit> units = new ArrayList<>();
		for (JsonNode node : array(parsed.get("units"), "parsedDocument.units")) {
			List<String> unitBlocks = new ArrayList<>();
			for (JsonNode id : array(node.get("blockIds"), "units[].blockIds")) {
				String blockId = text(id, "units[].blockIds[]");
				if (!blockIds.contains(blockId)) {
					throw new Violation("단위가 없는 블록을 가리킵니다: " + blockId);
				}
				unitBlocks.add(blockId);
			}
			JsonNode page = node.get("page");
			units.add(new Unit(text(node.get("unitId"), "units[].unitId"), integer(node.get("n"), "units[].n"),
				page != null && page.isIntegralNumber() ? page.intValue() : null, List.copyOf(unitBlocks)));
		}

		Map<String, String> locationSpec = new LinkedHashMap<>();
		JsonNode parseApi = object(parsed.get("extensions"), "extensions").get("parseApi");
		JsonNode spec = parseApi == null ? null : parseApi.get("locationSpec");
		if (spec != null && spec.isObject()) {
			for (String kind : spec.propertyNames()) {
				locationSpec.put(kind, spec.get(kind).isString() ? spec.get(kind).stringValue() : spec.get(kind).toString());
			}
		}
		JsonNode textSource = integration.get("textSource");
		return new Parsed(result.parseResultId(), result.documentStatus(),
			textSource == null || textSource.isNull() ? null : textSource.stringValue(), List.copyOf(blocks),
			List.copyOf(units), Map.copyOf(locationSpec));
	}

	private static TableCell tableCell(JsonNode annotation) {
		if (annotation == null || annotation.isNull()) {
			return null;
		}
		JsonNode table = object(annotation, "extensions.integration.blocks[]").get("table");
		if (table == null || table.isNull()) {
			return null;
		}
		JsonNode cellParagraph = table.get("cellParagraph");
		return new TableCell(text(table.get("tableId"), "table.tableId"), integer(table.get("row"), "table.row"),
			integer(table.get("column"), "table.column"), integer(table.get("rowSpan"), "table.rowSpan"),
			integer(table.get("columnSpan"), "table.columnSpan"),
			cellParagraph == null || cellParagraph.isNull() ? null : integer(cellParagraph, "table.cellParagraph"));
	}

	private static JsonNode object(JsonNode node, String name) {
		if (node == null || !node.isObject()) {
			throw new Violation(name + "가 객체가 아닙니다.");
		}
		return node;
	}

	private static JsonNode array(JsonNode node, String name) {
		if (node == null || !node.isArray()) {
			throw new Violation(name + "가 배열이 아닙니다.");
		}
		return node;
	}

	private static String text(JsonNode node, String name) {
		if (node == null || !node.isString() || node.stringValue().isEmpty()) {
			throw new Violation(name + "가 없습니다.");
		}
		return node.stringValue();
	}

	private static int integer(JsonNode node, String name) {
		if (node == null || !node.isIntegralNumber() || !node.canConvertToInt()) {
			throw new Violation(name + "가 정수가 아닙니다.");
		}
		return node.intValue();
	}

	/** AI {@code IntegratedBlock.kind}(닫힌 목록). */
	public enum BlockKind {
		TEXT, HEADING, TABLE_CELL, OTHER;

		static BlockKind of(String value) {
			try {
				return valueOf(value);
			} catch (IllegalArgumentException e) {
				throw new Violation("알 수 없는 블록 종류입니다: " + value);
			}
		}
	}

	/**
	 * 블록 하나의 원문 위치.
	 *
	 * @param location 받은 {@code location} 객체 그대로(복사본). 종류별 필드는 {@code locationSpec} 설명을 따른다
	 * @param page     {@code location.page}가 정수일 때만. 쪽 없는 위치면 null
	 * @param table    표 셀이면 셀 좌표, 아니면 null
	 */
	public record Block(String blockId, int order, BlockKind kind, String locationKind, JsonNode location,
						Integer page, TableCell table) {
	}

	/** 표 셀 좌표(0부터 행·열, 병합 크기, HWPX 셀 안 문단 번호). */
	public record TableCell(String tableId, int row, int column, int rowSpan, int columnSpan, Integer cellParagraph) {
	}

	/** 처리 단위(쪽 등). {@code page}는 쪽 없는 단위면 null. */
	public record Unit(String unitId, int n, Integer page, List<String> blockIds) {
	}

	/**
	 * @param documentStatus 문서 결과 상태(PARSED·PARTIAL·NO_TEXT·…). 작업 상태(SUCCEEDED 등)와 별개
	 * @param locationSpec   종류별 좌표 설명(있을 때만)
	 */
	public record Parsed(String parseResultId, DocumentStatus documentStatus, String textSource, List<Block> blocks,
						 List<Unit> units, Map<String, String> locationSpec) {
	}
}
