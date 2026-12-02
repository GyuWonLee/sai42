package a509.sai42.analysis.llm.application;

import java.util.*;
import tools.jackson.databind.JsonNode;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.DocumentExtractionResponse.*;

/** Reads extraction-response-v2 (계약 4.2 shape). Group membership decides the candidate kind; nothing is defaulted. */
public final class DocumentExtractionResponseParser {
    private final JsonFields json=new JsonFields(AssessmentFailure.Stage.EXTRACTION);
    public DocumentExtractionResponse parse(String content) {
        return parse(content,false);
    }
    public DocumentExtractionResponse parseScoped(String content) {
        return parse(content,true);
    }
    private DocumentExtractionResponse parse(String content,boolean scoped) {
        var root=json.parse(content);
        try {
            if(scoped && !ExtractionReview.SCHEMA.equals(json.text(root,"schemaVersion")))throw json.malformed("Scoped extraction schema mismatch");
            if(!scoped && (root.has("reviewItems")||root.has("processingNotes")||root.has("schemaVersion")))
                throw json.malformed("Scoped extraction fields require the scoped contract");
            List<DocumentRead> docs=new ArrayList<>(); List<Candidate> candidates=new ArrayList<>();
            for(var d:json.array(root,"documentReadStatus")) docs.add(new DocumentRead(json.uuid(d,"documentId"),json.enumValue(d,"status",ReadStatus.class),json.optionalText(d,"reason")));
            for(var c:json.array(root,"eligibilityCandidates")) candidates.add(candidate(c,Kind.ELIGIBILITY));
            for(var c:json.array(root,"officialCriteria")) candidates.add(candidate(c,officialKind(c)));
            for(var c:json.array(root,"officialBonusCriteria")) candidates.add(candidate(c,Kind.OFFICIAL_BONUS));
            for(var c:json.array(root,"taskCandidates")) candidates.add(candidate(c,Kind.TASK));
            return new DocumentExtractionResponse(json.uuid(root,"requestId"),json.text(root,"documentManifestHash"),docs,candidates,
                json.strings(root,"extractionCoverage"),json.strings(root,"unresolvedItems"),scoped?review(root):null);
        } catch(AssessmentFailure ex) { throw ex; } catch(RuntimeException ex) { throw json.malformed("Invalid extraction response"); }
    }
    private ExtractionReview review(JsonNode root) {
        var issues=new ArrayList<ExtractionReview.Issue>();
        for(var item:json.array(root,"reviewItems")) issues.add(new ExtractionReview.Issue(json.text(item,"issueId"),
            json.enumValue(item,"reason",ExtractionReview.Reason.class),json.enumValue(item,"scope",ExtractionReview.Scope.class),
            json.strings(item,"candidateIds"),json.text(item,"detail"),citations(item)));
        var notes=new ArrayList<ExtractionReview.ProcessingNote>();
        for(var item:json.array(root,"processingNotes"))notes.add(new ExtractionReview.ProcessingNote(
            json.enumValue(item,"code",ExtractionReview.NoteCode.class),json.text(item,"detail"),citations(item)));
        return new ExtractionReview(issues,notes);
    }
    private Kind officialKind(JsonNode c) {
        return switch(json.text(c,"evaluationType")) {
            case "QUANTITATIVE" -> Kind.OFFICIAL_QUANTITATIVE;
            case "QUALITATIVE" -> Kind.OFFICIAL_QUALITATIVE;
            default -> throw json.malformed("Unknown evaluationType");
        };
    }
    private Candidate candidate(JsonNode c,Kind kind) {
        return new Candidate(json.text(c,"candidateId"),json.optionalText(c,"parentId"),kind,json.text(c,"title"),json.text(c,"detail"),
            json.nullableNumber(c,"originalPoints"),json.optionalText(c,"unit"),json.optionalText(c,"method"),citations(c));
    }
    private List<Citation> citations(JsonNode c) {
        List<Citation> citations=new ArrayList<>();
        for(var ref:json.array(c,"noticeCitations")) {
            var page=ref.path("page");
            if(!page.isIntegralNumber() || !page.canConvertToInt()) throw json.malformed("Citation page must be an integer");
            citations.add(new Citation(json.uuid(ref,"documentId"),page.asInt(),json.text(ref,"location"),json.text(ref,"quote")));
        }
        return citations;
    }
}
