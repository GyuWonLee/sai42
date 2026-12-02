package a509.sai42.analysis.llm.application;
import java.math.BigDecimal;
import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.*;
/** Strict JSON reading for model output. Any shape problem is MALFORMED for the given stage; nothing is defaulted. */
final class JsonFields {
    private static final JsonMapper MAPPER=new JsonMapper();
    private final AssessmentFailure.Stage stage;
    JsonFields(AssessmentFailure.Stage stage) { this.stage=stage; }
    JsonNode parse(String text) {
        String body=stripFences(text);
        try { JsonNode node=MAPPER.readTree(body); if(!node.isObject()) throw malformed("Top-level JSON object expected"); return node; }
        catch(RuntimeException ex) { throw malformed("Model output is not valid JSON"); }
    }
    static String stripFences(String text) {
        String trimmed=text.strip();
        if(trimmed.startsWith("```")) { int first=trimmed.indexOf('\n'); int last=trimmed.lastIndexOf("```");
            if(first>0 && last>first) trimmed=trimmed.substring(first+1,last).strip(); }
        return trimmed;
    }
    AssessmentFailure malformed(String message) { return new AssessmentFailure(stage,AssessmentFailure.Kind.MALFORMED,message); }
    String text(JsonNode node,String field) { JsonNode value=node.path(field); if(!value.isString() || value.asString().isBlank()) throw malformed("Missing text: "+field); return value.asString(); }
    String optionalText(JsonNode node,String field) { JsonNode value=node.path(field); return value.isString() && !value.asString().isBlank()?value.asString():null; }
    boolean bool(JsonNode node,String field) { JsonNode value=node.path(field); if(!value.isBoolean()) throw malformed("Missing boolean: "+field); return value.asBoolean(); }
    UUID uuid(JsonNode node,String field) { String text=text(node,field); try { UUID id=UUID.fromString(text); if(!id.toString().equals(text)) throw malformed("Non-canonical UUID: "+field); return id; }
        catch(IllegalArgumentException ex) { throw malformed("Invalid UUID: "+field); } }
    BigDecimal nullableNumber(JsonNode node,String field) { JsonNode value=node.path(field); if(value.isMissingNode() || value.isNull()) return null;
        if(!value.isNumber()) throw malformed("Non-numeric score: "+field); return value.decimalValue(); }
    <E extends Enum<E>> E enumValue(JsonNode node,String field,Class<E> type) {
        String text=text(node,field); try { return Enum.valueOf(type,text); } catch(IllegalArgumentException ex) { throw malformed("Unknown value for "+field); }
    }
    <E extends Enum<E>> E nullableEnum(JsonNode node,String field,Class<E> type) {
        JsonNode value=node.path(field); return value.isMissingNode() || value.isNull()?null:enumValue(node,field,type);
    }
    JsonNode array(JsonNode node,String field) { JsonNode value=node.path(field); if(!value.isArray()) throw malformed("Missing array: "+field); return value; }
    List<String> strings(JsonNode node,String field) { List<String> values=new ArrayList<>(); for(JsonNode item:array(node,field)) { if(!item.isString() || item.asString().isBlank()) throw malformed("Non-text entry: "+field); values.add(item.asString()); } return values; }
    List<EvidenceRef> refs(JsonNode node,String field) {
        List<EvidenceRef> refs=new ArrayList<>();
        for(JsonNode item:array(node,field)) {
            if(!item.isObject()) throw malformed("Evidence ref must be an object");
            try { refs.add(new EvidenceRef(enumValue(item,"domain",EvidenceDomain.class),uuid(item,"evidenceId"),text(item,"fragmentId"),text(item,"textSha256"))); }
            catch(IllegalArgumentException ex) { throw malformed("Invalid evidence ref"); }
        }
        return refs;
    }
}
