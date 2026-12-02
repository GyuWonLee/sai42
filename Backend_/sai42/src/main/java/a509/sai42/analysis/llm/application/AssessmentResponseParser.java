package a509.sai42.analysis.llm.application;
import java.util.*;
import tools.jackson.databind.JsonNode;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.ScoringResponse.*;
/** LLM JSON envelope → common scoring response. Shape problems are MALFORMED, never zero scores. */
public final class AssessmentResponseParser {
    private final JsonFields json=new JsonFields(AssessmentFailure.Stage.SCORING);
    public ScoringResponse parse(String rawResponse) {
        JsonNode root=json.parse(rawResponse);
        try {
            return new ScoringResponse(json.uuid(root,"scoringRequestId"),json.text(root,"planHash"),items(root,"officialScores"),items(root,"bonusScores"),
                root.path("inputLimitations").isArray()?json.strings(root,"inputLimitations"):List.of(),summary(root.path("recommendationSummary")));
        } catch(IllegalArgumentException ex) { throw json.malformed("Scoring response violates the common model"); }
    }
    /** scoring-response-v2. 키가 없거나 null이면 추천 이유 없음(v1 응답 포함). 객체인데 모양이 다르면 MALFORMED. */
    private RecommendationSummary summary(JsonNode node) {
        if(node.isMissingNode() || node.isNull()) return null;
        if(!node.isObject()) throw new IllegalArgumentException("recommendationSummary");
        return new RecommendationSummary(json.text(node,"text"),json.refs(node,"evidence"));
    }
    private List<ItemScore> items(JsonNode root,String field) {
        List<ItemScore> items=new ArrayList<>();
        for(JsonNode item:json.array(root,field)) items.add(new ItemScore(json.text(item,"itemRef"),json.enumValue(item,"status",EvaluationStatus.class),
            json.nullableNumber(item,"score"),json.optionalText(item,"reason"),json.refs(item,"evidence")));
        return items;
    }
}
