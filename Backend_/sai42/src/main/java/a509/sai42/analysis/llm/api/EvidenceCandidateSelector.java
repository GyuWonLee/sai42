package a509.sai42.analysis.llm.api;
import java.util.*;
/**
 * Replacement point A. Narrows company evidence per query without touching official items, gates or the criteria
 * list. A rule-based and a reranker implementation produce the same kind of output; a failure is a failure, never a
 * silent switch to the other implementation.
 */
public interface EvidenceCandidateSelector {
    Selection select(SelectionRequest request);
    record Query(String queryId,String text) {
        public Query { if(queryId==null || queryId.isBlank() || text==null || text.isBlank()) throw new IllegalArgumentException("query"); }
    }
    record SelectionRequest(List<Query> queries,List<AllowedEvidence> candidates,int maxCandidatesPerQuery,int maxQueries) {
        public SelectionRequest { queries=List.copyOf(queries); candidates=List.copyOf(candidates);
            if(maxCandidatesPerQuery<=0 || maxQueries<=0) throw new IllegalArgumentException("budget");
            ClassificationInput.unique(queries.stream().map(Query::queryId).toList(),"queryId");
            ClassificationInput.unique(candidates.stream().map(AllowedEvidence::ref).toList(),"candidate"); }
    }
    /** selectedByQuery keeps the per-query mapping; selected is the union actually transmitted. */
    record Selection(AssessmentExecutionManifest.SelectionMethod method,String selectorVersion,Map<String,List<EvidenceRef>> selectedByQuery,
                     List<CoverageNote> coverage) {
        public Selection { Objects.requireNonNull(method); if(selectorVersion==null || selectorVersion.isBlank()) throw new IllegalArgumentException("selectorVersion");
            Map<String,List<EvidenceRef>> copy=new TreeMap<>(); selectedByQuery.forEach((k,v)->copy.put(k,EvidenceRef.sorted(v)));
            selectedByQuery=Collections.unmodifiableMap(copy); coverage=List.copyOf(coverage); }
        public Set<EvidenceRef> selected() { Set<EvidenceRef> all=new TreeSet<>(); selectedByQuery.values().forEach(all::addAll); return Collections.unmodifiableSet(all); }
    }
}
