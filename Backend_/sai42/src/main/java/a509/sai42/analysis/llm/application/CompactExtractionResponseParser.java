package a509.sai42.analysis.llm.application;

import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import a509.sai42.analysis.llm.api.*;

/** Versioned transport projection only. No evidence text, IDs, scores or uncertainty is inferred. */
public final class CompactExtractionResponseParser {
    public static final String SCHEMA = "extraction-response-v3-compact";
    private static final JsonMapper MAPPER = new JsonMapper();
    private final JsonFields json = new JsonFields(AssessmentFailure.Stage.EXTRACTION);

    public DocumentExtractionResponse parse(String content, DocumentExtractionInput input) {
        var root = json.parse(content);
        if (!new HashSet<>(root.propertyNames()).equals(Set.of("r", "h", "d", "c", "e", "o", "b", "t", "x", "u")))
            throw json.malformed("Compact extraction keys differ");
        var expanded = MAPPER.createObjectNode();
        expanded.set("requestId", root.path("r"));
        expanded.set("documentManifestHash", root.path("h"));
        var docs = expanded.putArray("documentReadStatus");
        for (var row : json.array(root, "d")) {
            tuple(row, 3);
            nullableText(row.get(2));
            var d = docs.addObject().put("documentId", document(row.get(0), input));
            d.set("status", row.get(1)); d.set("reason", row.get(2));
        }
        var citations = new ArrayList<ObjectNode>();
        for (var row : json.array(root, "c")) {
            tuple(row, 4);
            int page = index(row.get(1), Integer.MAX_VALUE);
            if (page == 0) throw json.malformed("Citation page must be positive");
            var citation = MAPPER.createObjectNode().put("documentId", document(row.get(0), input)).put("page", page);
            citation.set("location", row.get(2)); citation.set("quote", row.get(3));
            // Validate even unreferenced definitions: no silent type conversion or discarded malformed text.
            json.text(citation, "location"); json.text(citation, "quote");
            citations.add(citation);
        }
        var used = new HashSet<Integer>();
        candidates(root, "e", expanded.putArray("eligibilityCandidates"), false, citations, used);
        candidates(root, "o", expanded.putArray("officialCriteria"), true, citations, used);
        candidates(root, "b", expanded.putArray("officialBonusCriteria"), false, citations, used);
        candidates(root, "t", expanded.putArray("taskCandidates"), false, citations, used);
        if (used.size() != citations.size()) throw json.malformed("Unreferenced citation definition");
        expanded.set("extractionCoverage", json.array(root, "x"));
        expanded.set("unresolvedItems", json.array(root, "u"));
        return new DocumentExtractionResponseParser().parse(MAPPER.writeValueAsString(expanded));
    }

    private void candidates(JsonNode root, String key, ArrayNode target, boolean official,
                            List<ObjectNode> citations, Set<Integer> used) {
        for (var row : json.array(root, key)) {
            tuple(row, official ? 9 : 8);
            var c = target.addObject(); int p = 0;
            c.set("candidateId", row.get(p++));
            nullableText(row.get(p)); c.set("parentId", row.get(p++));
            if (official) c.set("evaluationType", row.get(p++));
            c.set("title", row.get(p++)); c.set("detail", row.get(p++));
            c.set("originalPoints", row.get(p++));
            nullableText(row.get(p)); c.set("unit", row.get(p++));
            nullableText(row.get(p)); c.set("method", row.get(p++));
            var refs = row.get(p);
            if (!refs.isArray() || refs.isEmpty()) throw json.malformed("Citation references required");
            var expanded = c.putArray("noticeCitations"); var unique = new HashSet<Integer>();
            for (var ref : refs) {
                int i = index(ref, citations.size());
                if (!unique.add(i)) throw json.malformed("Duplicate citation reference");
                used.add(i); expanded.add(citations.get(i));
            }
        }
    }
    private String document(JsonNode value, DocumentExtractionInput input) {
        return input.documents().get(index(value, input.documents().size())).documentId().toString();
    }
    private int index(JsonNode value, int size) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 0 || value.asInt() >= size)
            throw json.malformed("Compact reference outside fixed input");
        return value.asInt();
    }
    private void tuple(JsonNode row, int size) {
        if (!row.isArray() || row.size() != size) throw json.malformed("Compact tuple shape differs");
    }
    private void nullableText(JsonNode value) {
        if (!value.isNull() && (!value.isString() || value.asString().isBlank()))
            throw json.malformed("Optional compact text must be null or nonblank text");
    }
}
