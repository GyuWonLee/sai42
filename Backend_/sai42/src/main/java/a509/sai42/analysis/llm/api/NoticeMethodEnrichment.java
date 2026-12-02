package a509.sai42.analysis.llm.api;

import java.util.*;
import a509.sai42.analysis.llm.application.AdoptedNoticePreparation;

/** The only model-owned values are method proposals and supporting references. */
public final class NoticeMethodEnrichment {
    private NoticeMethodEnrichment(){}
    public static final String PROMPT="notice-methods-v1",SCHEMA="notice-methods-response-v1";
    /** v2 adds an adopted-entity scoped source review. v1 requests, responses and stored calls are unchanged. */
    public static final String PROMPT_V2="notice-methods-v2",SCHEMA_V2="notice-methods-response-v2-scoped";
    /** v3(11-16): v2와 같은 응답 스키마이고 원문 검토 이슈 기준만 좁혔다(채택 값을 바꾸는 차이만 보고). 기록된 v2 실행과 구별하려고 버전을 올린다. */
    public static final String PROMPT_V3="notice-methods-v3";
    public static boolean adopted(String promptVersion){return PROMPT.equals(promptVersion)||scoped(promptVersion);}
    public static boolean scoped(String promptVersion){return PROMPT_V2.equals(promptVersion)||PROMPT_V3.equals(promptVersion);}
    public static String schema(String promptVersion){return scoped(promptVersion)?SCHEMA_V2:PROMPT.equals(promptVersion)?SCHEMA:null;}
    /**
     * v2 recorded result. The shape of documents, unresolved and review matches extraction-response-v4-scoped so the BE3
     * guard checks the same fields. review.issues[].candidateIds hold adopted rule/criterion/task identifiers, never new facts.
     */
    public record ScopedResponse(UUID requestId,String inputChecksum,String documentManifestHash,String adoptionChecksum,
                                 List<DocumentExtractionResponse.DocumentRead> documents,List<String> unresolved,List<Item> methods,ExtractionReview review) {
        public ScopedResponse {
            Objects.requireNonNull(requestId);Objects.requireNonNull(review);
            documents=List.copyOf(documents);unresolved=List.copyOf(unresolved);methods=List.copyOf(methods);
        }
        public String checksum(){return CanonicalHashing.sha256(this);}
        public Validated validate(Input input){
            var methodMap=new Response(requestId,inputChecksum,documentManifestHash,adoptionChecksum,methods).validate(input);
            Set<UUID> manifest=new HashSet<>();input.documents().documents().forEach(d->manifest.add(d.documentId()));
            Set<UUID> read=new HashSet<>();
            for(var doc:documents)if(doc==null||doc.documentId()==null||doc.status()==null||!manifest.contains(doc.documentId())||!read.add(doc.documentId())
                ||doc.status()!=DocumentExtractionResponse.ReadStatus.COMPLETE&&(doc.reason()==null||doc.reason().isBlank()))throw invalid();
            if(!read.equals(manifest)||unresolved.stream().anyMatch(u->u==null||u.isBlank())||!review.processingNotes().isEmpty())throw invalid();
            Set<String> known=new HashSet<>();var fixed=input.adopted().fixed();
            fixed.eligibilityRules().forEach(r->known.add(r.ruleId().toString()));fixed.criteria().forEach(c->known.add(c.criterionId().toString()));
            fixed.tasks().forEach(t->known.add(t.taskId().toString()));
            Set<String> issueIds=new HashSet<>();
            for(var issue:review.issues()){
                if(issue.issueId()==null||issue.issueId().isBlank()||!issueIds.add(issue.issueId())||issue.reason()==null||issue.scope()==null
                    ||issue.detail()==null||issue.detail().isBlank()||issue.candidateIds().isEmpty()||issue.citations().isEmpty()
                    ||new HashSet<>(issue.candidateIds()).size()!=issue.candidateIds().size()||!known.containsAll(issue.candidateIds()))throw invalid();
                for(var c:issue.citations())if(c==null||c.documentId()==null||!manifest.contains(c.documentId())||c.page()<=0
                    ||c.location()==null||c.location().isBlank()||c.quote()==null||c.quote().isBlank()||c.quote().length()>MAX_REVIEW_QUOTE)throw invalid();
            }
            boolean complete=documents.stream().allMatch(d->d.status()==DocumentExtractionResponse.ReadStatus.COMPLETE)&&unresolved.isEmpty();
            return new Validated(methodMap,review,complete);
        }
        @Override public String toString(){return "ScopedMethodResponse[requestId="+requestId+", contents=REDACTED]";}
    }
    static final int MAX_REVIEW_QUOTE=500;
    /** Structurally valid v2 result. The server, not the model, decides which holds follow from the review. */
    public record Validated(Map<UUID,String> methods,ExtractionReview review,boolean documentsComplete) {
        public Validated {methods=Map.copyOf(methods);Objects.requireNonNull(review);}
    }
    public record Input(DocumentExtractionInput documents,AdoptedNoticePreparation adopted) {
        public Input {Objects.requireNonNull(documents);Objects.requireNonNull(adopted);adopted.requireDocuments(documents.documents());}
        public String checksum(){return CanonicalHashing.sha256(Map.of("source",AdoptedNoticePreparation.VERSION,"documentInput",documents.checksum(),"adoption",adopted.checksum()));}
        @Override public String toString(){return "MethodInput[contents=REDACTED]";}
    }
    public enum Method { QUALITATIVE,QUANTITATIVE,UNKNOWN }
    public record Citation(UUID spanId,String quote,Integer page) {
        public Citation {Objects.requireNonNull(spanId);if(quote==null||quote.isBlank()||page==null||page<=0)throw new IllegalArgumentException("Method citation");}
    }
    public record Item(UUID criterionId,Method method,String reason,List<Citation> citations) {
        public Item {Objects.requireNonNull(criterionId);Objects.requireNonNull(method);if(reason==null||reason.isBlank())throw new IllegalArgumentException("Method reason");citations=List.copyOf(citations);}
    }
    public record Response(UUID requestId,String inputChecksum,String documentManifestHash,String adoptionChecksum,List<Item> methods) {
        public Response {Objects.requireNonNull(requestId);methods=List.copyOf(methods);}
        public String checksum(){return CanonicalHashing.sha256(this);}
        public Map<UUID,String> validate(Input input){
            if(!input.documents().requestId().equals(requestId)||!input.checksum().equals(inputChecksum)
                ||!input.documents().documentManifestHash().equals(documentManifestHash)||!input.adopted().checksum().equals(adoptionChecksum))throw invalid();
            var expected=new TreeMap<UUID,List<a509.sai42.analysis.input.NoticeAdoptedEvidenceSource.Span>>();
            input.adopted().methodTargets().forEach(c->expected.put(c.criterionId(),input.adopted().evidence().byEntity().get(c.criterionId())));
            var seen=new HashSet<UUID>();var out=new TreeMap<UUID,String>();
            for(var item:methods){
                if(!expected.containsKey(item.criterionId())||!seen.add(item.criterionId()))throw invalid();
                if(item.method()==Method.UNKNOWN){if(!item.citations().isEmpty())throw invalid();continue;}
                if(item.citations().isEmpty())throw invalid();
                for(var citation:item.citations())if(expected.get(item.criterionId()).stream().noneMatch(s->s.spanId().equals(citation.spanId())
                    &&quoted(s.quote(),citation.quote())&&(s.page()==null||s.page().equals(citation.page()))))throw invalid();
                out.put(item.criterionId(),item.method().name());
            }
            if(!seen.equals(expected.keySet()))throw invalid();
            return Map.copyOf(out);
        }
        @Override public String toString(){return "MethodResponse[requestId="+requestId+", contents=REDACTED]";}
    }
    /**
     * 인용이 근거 구간 문구의 일부인지(11-16). 공백(띄어쓰기·줄바꿈·탭·NBSP 등) 차이는 무시하고 나머지 글자는 그대로 비교한다.
     * PDF에서 줄이 바뀐 자리를 모델이 붙여 읽어도("문서를관리하는") 같은 인용으로 본다. 공백만 있는 인용은 받지 않는다.
     */
    static boolean quoted(String anchor,String quote){
        String q=withoutSpace(quote);
        return !q.isEmpty()&&withoutSpace(anchor).contains(q);
    }
    private static String withoutSpace(String text){
        var out=new StringBuilder(text.length());
        text.codePoints().filter(c->!Character.isWhitespace(c)&&!Character.isSpaceChar(c)).forEach(out::appendCodePoint);
        return out.toString();
    }
    private static AssessmentFailure invalid(){return new AssessmentFailure(AssessmentFailure.Stage.EXTRACTION,AssessmentFailure.Kind.VALIDATION,"Method enrichment differs from the fixed adopted source");}
}
