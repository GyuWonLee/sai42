package a509.sai42.analysis.llm.application;
import java.util.*;
import java.util.regex.Pattern;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.AssessmentExecutionManifest.SelectionMethod;
/**
 * Replacement point A, current implementation. Deterministic lexical overlap ranks each query's candidates; ties
 * break on the evidence key. Anything cut by the per-query budget is recorded as OMITTED, never as surveyed.
 */
public final class RuleBasedEvidenceSelector implements EvidenceCandidateSelector {
    public static final String VERSION="rules-v1";
    private static final Pattern TOKEN=Pattern.compile("[\\p{L}\\p{N}]{2,}");
    @Override public Selection select(SelectionRequest request) {
        if(request.queries().size()>request.maxQueries())
            throw new AssessmentFailure(AssessmentFailure.Stage.EVIDENCE_SELECTION,AssessmentFailure.Kind.BUDGET,"Query count exceeds budget");
        Map<String,List<EvidenceRef>> selected=new TreeMap<>(); List<CoverageNote> coverage=new ArrayList<>();
        for(var query:request.queries()) {
            Set<String> tokens=tokens(query.text());
            List<AllowedEvidence> ranked=new ArrayList<>(request.candidates());
            Map<EvidenceRef,Integer> overlap=new HashMap<>();
            for(var candidate:ranked) overlap.put(candidate.ref(),overlap(tokens,candidate.text()));
            ranked.sort(Comparator.<AllowedEvidence>comparingInt(c->-overlap.get(c.ref())).thenComparing(AllowedEvidence::ref));
            int keep=Math.min(ranked.size(),request.maxCandidatesPerQuery());
            selected.put(query.queryId(),ranked.subList(0,keep).stream().map(AllowedEvidence::ref).toList());
            if(ranked.size()>keep) coverage.add(new CoverageNote(CoverageNote.Kind.OMITTED,query.queryId(),"CANDIDATE_BUDGET_EXCEEDED",ranked.size()-keep));
        }
        if(request.candidates().isEmpty()) coverage.add(new CoverageNote(CoverageNote.Kind.UNPROCESSED,"company-evidence","NO_USABLE_EVIDENCE",0));
        return new Selection(SelectionMethod.RULES,VERSION,selected,coverage);
    }
    static Set<String> tokens(String text) {
        Set<String> tokens=new HashSet<>(); var matcher=TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        while(matcher.find()) tokens.add(matcher.group());
        return tokens;
    }
    private static int overlap(Set<String> queryTokens,String text) {
        Set<String> candidate=tokens(text); int count=0;
        for(String token:queryTokens) if(candidate.contains(token)) count++;
        return count;
    }
}
