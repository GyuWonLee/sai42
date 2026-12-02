package a509.sai42.analysis.llm.application;

import java.util.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.*;
import a509.sai42.analysis.llm.api.*;

/** Lossless transport: each immutable evidence identity occurs once; item references use table indexes. */
public final class IndexedClassificationInput {
    public static final String VERSION="classification-input-indexed-v1";
    private static final JsonMapper JSON=new JsonMapper();
    private IndexedClassificationInput(){}
    public static ObjectNode encode(ClassificationInput input){
        ObjectNode root=JSON.valueToTree(input);var index=new HashMap<JsonNode,Integer>();var table=JSON.createArrayNode();
        for(var evidence:root.path("allowedEvidence")){
            var ref=evidence.path("ref");index.put(ref,table.size());
            var tuple=table.addArray();tuple.add(ref.path("domain")).add(ref.path("evidenceId")).add(ref.path("fragmentId")).add(ref.path("textSha256"))
                .add(evidence.path("text")).add(evidence.path("sourceType")).add(evidence.path("scope")).add(evidence.path("locator"));
        }
        for(String group:List.of("eligibilityRules","officialCriteria","tasks"))for(var item:root.path(group))((ObjectNode)item).set("noticeEvidence",indexes(item.path("noticeEvidence"),index));
        for(var item:root.path("company"))((ObjectNode)item).set("evidence",indexes(item.path("evidence"),index));
        var selected=root.path("evidenceSelection").path("selectedByQuery");
        if(selected.isObject())for(var entry:new ArrayList<>(selected.properties()))((ObjectNode)selected).set(entry.getKey(),indexes(entry.getValue(),index));
        root.set("allowedEvidence",table);root.put("evidenceEncoding",VERSION);return root;
    }
    private static ArrayNode indexes(JsonNode refs,Map<JsonNode,Integer> index){var result=JSON.createArrayNode();for(var ref:refs){Integer position=index.get(ref);if(position==null)result.add(ref);else result.add(position);}return result;}
    /** Used to verify/review recorded transport without changing the immutable domain input. */
    public static ClassificationInput decode(JsonNode value){
        if(!value.isObject())throw new IllegalArgumentException("Evidence input object");
        ObjectNode root=(ObjectNode)value.deepCopy();if(!VERSION.equals(root.path("evidenceEncoding").asString()))throw new IllegalArgumentException("Evidence encoding");root.remove("evidenceEncoding");
        var table=JSON.createArrayNode();var refs=new ArrayList<JsonNode>();
        for(var tuple:root.path("allowedEvidence")){
            if(!tuple.isArray()||tuple.size()!=8)throw new IllegalArgumentException("Evidence tuple");
            var ref=JSON.createObjectNode();ref.set("domain",tuple.get(0));ref.set("evidenceId",tuple.get(1));ref.set("fragmentId",tuple.get(2));ref.set("textSha256",tuple.get(3));refs.add(ref);
            var entry=table.addObject();entry.set("ref",ref);entry.set("text",tuple.get(4));entry.set("sourceType",tuple.get(5));entry.set("scope",tuple.get(6));entry.set("locator",tuple.get(7));
        }
        for(String group:List.of("eligibilityRules","officialCriteria","tasks"))for(var item:root.path(group))((ObjectNode)item).set("noticeEvidence",refs(item.path("noticeEvidence"),refs));
        for(var item:root.path("company"))((ObjectNode)item).set("evidence",refs(item.path("evidence"),refs));
        var selected=root.path("evidenceSelection").path("selectedByQuery");
        if(selected.isObject())for(var entry:new ArrayList<>(selected.properties()))((ObjectNode)selected).set(entry.getKey(),refs(entry.getValue(),refs));
        root.set("allowedEvidence",table);return JSON.treeToValue(root,ClassificationInput.class);
    }
    private static ArrayNode refs(JsonNode positions,List<JsonNode> refs){var result=JSON.createArrayNode();for(var position:positions){if(position.isObject()){JSON.treeToValue(position,EvidenceRef.class);result.add(position);continue;}if(!position.isIntegralNumber()||!position.canConvertToInt()||position.asInt()<0||position.asInt()>=refs.size())throw new IllegalArgumentException("Evidence index");result.add(refs.get(position.asInt()));}return result;}
}
