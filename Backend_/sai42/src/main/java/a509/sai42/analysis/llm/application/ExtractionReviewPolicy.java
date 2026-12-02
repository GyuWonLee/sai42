package a509.sai42.analysis.llm.application;

import java.util.*;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.ExtractionReview.*;

/** Conservative stage admission. Legacy free text stays whole-input review; never classify it by keywords. */
public final class ExtractionReviewPolicy {
    public record Decision(Set<Scope> heldScopes,Map<Scope,Set<String>> heldCandidates) {
        public Decision {
            heldScopes=Set.copyOf(heldScopes);
            var copy=new EnumMap<Scope,Set<String>>(Scope.class);
            heldCandidates.forEach((key,value)->copy.put(key,Set.copyOf(value)));
            heldCandidates=Collections.unmodifiableMap(copy);
        }
        public boolean allows(Scope scope) { return !heldScopes.contains(Scope.WHOLE_INPUT)&&!heldScopes.contains(scope); }
        /**
         * Diagnostic item partition only. The current execution conservatively defers all official and bonus
         * calculations for a scoped eligibility/official issue; it does not yet use this for per-item scoring.
         */
        public boolean allowsCandidate(Scope scope,String candidateId) {
            return !heldScopes.contains(Scope.WHOLE_INPUT)&&!heldCandidates.getOrDefault(scope,Set.of()).contains(candidateId);
        }
    }
    public Decision assess(DocumentExtractionResponse response) {
        var scopes=EnumSet.noneOf(Scope.class);
        var candidates=new EnumMap<Scope,Set<String>>(Scope.class);
        if(!response.unresolved().isEmpty() || response.candidates().isEmpty()
            || response.documents().stream().anyMatch(d->d.status()!=DocumentExtractionResponse.ReadStatus.COMPLETE))
            scopes.add(Scope.WHOLE_INPUT);
        if(response.review()!=null) {
            for(var c:response.candidates()) if(c.kind().official()&&(c.maxScore()==null||c.method()==null||c.method().isBlank())) {
                scopes.add(Scope.OFFICIAL_SCORING);candidates.computeIfAbsent(Scope.OFFICIAL_SCORING,k->new TreeSet<>()).add(c.candidateId());
            }
            var ids=new HashSet<String>();
            for(var issue:response.review().issues()) {
                if(issue.issueId()==null||issue.issueId().isBlank()||!ids.add(issue.issueId())||issue.reason()==null||issue.scope()==null
                    ||issue.detail()==null||issue.detail().isBlank()||issue.citations().isEmpty()) throw invalid();
                if(issue.scope()==Scope.WHOLE_INPUT ? !issue.candidateIds().isEmpty() : issue.candidateIds().isEmpty()) throw invalid();
                if(new HashSet<>(issue.candidateIds()).size()!=issue.candidateIds().size())throw invalid();
                for(String id:issue.candidateIds()) {
                    var candidate=response.candidates().stream().filter(c->c.candidateId().equals(id)).findFirst().orElseThrow(ExtractionReviewPolicy::invalid);
                    boolean matches=switch(issue.scope()) {
                        case ELIGIBILITY->candidate.kind()==DocumentExtractionResponse.Kind.ELIGIBILITY;
                        case OFFICIAL_SCORING->candidate.kind().official();
                        case TASK_FIT->candidate.kind()==DocumentExtractionResponse.Kind.TASK;
                        case WHOLE_INPUT->false;
                    };
                    if(!matches)throw invalid();
                }
                issue.citations().forEach(c->validateCitation(response,c));
                scopes.add(issue.scope());
                candidates.computeIfAbsent(issue.scope(),k->new TreeSet<>()).addAll(issue.candidateIds());
                // A formula attached to a parent also constrains its descendants; never reopen its scored leaves.
                for(var candidate:response.candidates()) {
                    var node=candidate;var visited=new HashSet<String>();
                    while(node.parentId()!=null) {
                        if(!visited.add(node.candidateId()))throw invalid();
                        if(issue.candidateIds().contains(node.parentId())) {
                            candidates.get(issue.scope()).add(candidate.candidateId());break;
                        }
                        String parent=node.parentId();
                        node=response.candidates().stream().filter(c->c.candidateId().equals(parent)).findFirst().orElseThrow(ExtractionReviewPolicy::invalid);
                    }
                }
            }
            for(var note:response.review().processingNotes()) {
                if(note.code()==null||note.detail()==null||note.detail().isBlank()||note.citations().isEmpty())throw invalid();
                if(note.code()==NoteCode.NO_BONUS_FOUND&&response.candidates().stream().anyMatch(c->c.kind()==DocumentExtractionResponse.Kind.OFFICIAL_BONUS))throw invalid();
                if(note.code()==NoteCode.MISSING_OPTIONAL_UNIT_PRESERVED&&response.candidates().stream().noneMatch(c->c.kind().official()
                    // Location is a human-readable description; document/page/exact quote identify this informational note.
                    &&c.maxScore()!=null&&c.unit()==null&&c.citations().stream().anyMatch(anchor->note.citations().stream().anyMatch(ref->
                        anchor.documentId().equals(ref.documentId())&&anchor.page()==ref.page()&&anchor.quote().equals(ref.quote())))))throw invalid();
                note.citations().forEach(c->validateCitation(response,c));
            }
        }
        return new Decision(scopes,candidates);
    }
    private static void validateCitation(DocumentExtractionResponse response,DocumentExtractionResponse.Citation citation) {
        if(citation.page()<1||citation.location()==null||citation.location().isBlank()||citation.quote()==null||citation.quote().isBlank()
            ||response.documents().stream().noneMatch(d->d.documentId().equals(citation.documentId())))throw invalid();
    }
    private static AssessmentFailure invalid() {
        return new AssessmentFailure(AssessmentFailure.Stage.EXTRACTION,AssessmentFailure.Kind.VALIDATION,"Invalid scoped source review");
    }
}
