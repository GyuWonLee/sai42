package a509.sai42.analysis.llm.application;
import java.util.*;
import tools.jackson.databind.JsonNode;
import a509.sai42.analysis.eligibility.JudgmentStatus;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.ClassificationResponse.*;
/** LLM JSON envelope → common classification response. Shape problems are MALFORMED; meaning is validated later. */
public final class ClassificationResponseParser {
    private final JsonFields json=new JsonFields(AssessmentFailure.Stage.CLASSIFICATION);
    public ClassificationResponse parse(String rawResponse) {
        JsonNode root=json.parse(rawResponse);
        try {
            List<GateCandidate> gates=new ArrayList<>();
            for(JsonNode item:json.array(root,"gateCandidates")) gates.add(new GateCandidate(json.uuid(item,"ruleId"),json.nullableEnum(item,"candidate",JudgmentStatus.class),
                json.bool(item,"notApplicable"),json.optionalText(item,"reason"),json.refs(item,"evidence")));
            List<OfficialMapping> officials=new ArrayList<>();
            for(JsonNode item:json.array(root,"officialMappings")) officials.add(new OfficialMapping(json.uuid(item,"criterionId"),json.strings(item,"criteriaCodes"),
                json.bool(item,"evaluable"),json.optionalText(item,"reason"),json.refs(item,"companyEvidence")));
            List<BonusCandidate> bonus=new ArrayList<>();
            for(JsonNode item:json.array(root,"bonusCandidates")) bonus.add(new BonusCandidate(json.text(item,"criterionCode"),json.optionalText(item,"targetScope"),
                json.optionalText(item,"distinctReason"),json.refs(item,"companyEvidence"),json.refs(item,"noticeEvidence")));
            List<OverlapEntry> overlap=new ArrayList<>();
            for(JsonNode item:json.array(root,"overlapMap")) overlap.add(new OverlapEntry(json.text(item,"criterionCode"),json.uuid(item,"targetId"),
                json.enumValue(item,"targetKind",TargetKind.class),json.enumValue(item,"relation",Relation.class),json.optionalText(item,"overlappingScope"),
                json.optionalText(item,"remainingScope"),json.optionalText(item,"reason")));
            List<Unresolved> unresolved=new ArrayList<>();
            for(JsonNode item:json.array(root,"unresolved")) unresolved.add(new Unresolved(json.text(item,"code"),json.text(item,"subject"),json.optionalText(item,"detail")));
            return new ClassificationResponse(json.uuid(root,"classificationRequestId"),json.text(root,"inputHash"),json.text(root,"classificationPolicyVersion"),
                json.text(root,"promptVersion"),gates,officials,bonus,overlap,unresolved);
        } catch(IllegalArgumentException ex) { throw json.malformed("Classification response violates the common model"); }
    }
}
