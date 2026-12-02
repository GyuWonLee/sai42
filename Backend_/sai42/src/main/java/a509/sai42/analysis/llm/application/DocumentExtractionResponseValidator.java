package a509.sai42.analysis.llm.application;

import java.util.*;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.DocumentExtractionResponse.*;

public final class DocumentExtractionResponseValidator {
    public enum Verdict { READY_FOR_BE2_REVIEW, SCOPED_REVIEW, REVIEW_REQUIRED }
    public Verdict validate(DocumentExtractionInput input, DocumentExtractionResponse response) {
        if(!input.requestId().equals(response.requestId()) || !input.documentManifestHash().equals(response.documentManifestHash())) throw reject("Extraction response identity mismatch");
        Set<UUID> expected=new HashSet<>();input.documents().forEach(d->expected.add(d.documentId()));
        Set<UUID> seen=new HashSet<>();boolean review=!response.unresolved().isEmpty();
        for(var d:response.documents()) {
            if(d.documentId()==null || d.status()==null || !expected.contains(d.documentId()) || !seen.add(d.documentId())) throw reject("Unexpected document read result");
            if(d.status()!=ReadStatus.COMPLETE) { if(d.reason()==null || d.reason().isBlank()) throw reject("Incomplete document needs a reason"); review=true; }
        }
        if(!seen.equals(expected)) throw reject("Missing document read result");
        Map<String,Candidate> byId=new HashMap<>();
        for(var c:response.candidates()) {
            if(c.candidateId()==null || c.candidateId().isBlank() || c.kind()==null || c.title()==null || c.title().isBlank()
                || c.detail()==null || c.detail().isBlank() || byId.putIfAbsent(c.candidateId(),c)!=null || c.citations().isEmpty()) throw reject("Invalid extraction candidate");
            if(c.maxScore()!=null && c.maxScore().signum()<0) throw reject("Negative official score");
            // Preserve the legacy whole-response hold; scoped contracts use the review policy below.
            boolean scored=c.kind()!=Kind.ELIGIBILITY && c.kind()!=Kind.TASK;
            if(scored && response.review()==null && (c.maxScore()==null || c.method()==null || c.method().isBlank())) review=true;
            for(var citation:c.citations()) if(!expected.contains(citation.documentId()) || citation.page()<1
                || citation.location()==null || citation.location().isBlank() || citation.quote()==null || citation.quote().isBlank()) throw reject("Invalid source citation");
        }
        for(var c:response.candidates()) {
            Set<String> ancestors=new HashSet<>();var node=c;
            while(node.parentId()!=null) {
                if(!ancestors.add(node.candidateId()) || !byId.containsKey(node.parentId())) throw reject("Invalid candidate hierarchy");
                node=byId.get(node.parentId());
            }
        }
        // A claimed complete empty response is not proof of normal zero tasks/criteria.
        if(response.candidates().isEmpty()) review=true;
        var scoped=new ExtractionReviewPolicy().assess(response);
        if(review || scoped.heldScopes().contains(ExtractionReview.Scope.WHOLE_INPUT))return Verdict.REVIEW_REQUIRED;
        return scoped.heldScopes().isEmpty()?Verdict.READY_FOR_BE2_REVIEW:Verdict.SCOPED_REVIEW;
    }
    private static AssessmentFailure reject(String message) { return new AssessmentFailure(AssessmentFailure.Stage.EXTRACTION,AssessmentFailure.Kind.VALIDATION,message); }
}
