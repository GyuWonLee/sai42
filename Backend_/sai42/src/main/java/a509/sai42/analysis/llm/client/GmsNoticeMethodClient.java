package a509.sai42.analysis.llm.client;

import java.time.Clock;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.api.NoticeMethodEnrichment.*;
import a509.sai42.analysis.llm.config.*;
import a509.sai42.analysis.llm.persistence.*;
import a509.sai42.analysis.llm.client.wire.*;
import static a509.sai42.analysis.llm.api.AssessmentFailure.*;

/**
 * PDF-only source transport. The recorded model result contains methods (v1) or methods plus an adopted-entity scoped
 * source review (v2, default off); adopted facts remain server-owned in both versions.
 */
@Component
@ConditionalOnProperty(name="sai42.analysis.llm.adopted-input.enabled",havingValue="true")
public final class GmsNoticeMethodClient {
    private final RestClient http;private final LlmAssessmentProperties llm;private final GmsExtractionProperties config;
    private final AssessmentPromptRegistry prompts;private final Clock clock;private final boolean scopedReview;
    private final JsonMapper json=new JsonMapper();
    @Autowired public GmsNoticeMethodClient(RestClient.Builder builder,LlmAssessmentProperties llm,GmsExtractionProperties config,AssessmentPromptRegistry prompts,
            @Value("${sai42.analysis.llm.adopted-input.scoped-review-enabled:true}") boolean scopedReview){
        this(builder.requestFactory(PaidCallHttp.requestFactory(llm.timeout(),llm.timeout())).baseUrl(llm.baseUrl()).build(),llm,config,prompts,Clock.systemUTC(),scopedReview);
    }
    public GmsNoticeMethodClient(RestClient http,LlmAssessmentProperties llm,GmsExtractionProperties config,AssessmentPromptRegistry prompts,Clock clock){
        this(http,llm,config,prompts,clock,false);
    }
    public GmsNoticeMethodClient(RestClient http,LlmAssessmentProperties llm,GmsExtractionProperties config,AssessmentPromptRegistry prompts,Clock clock,boolean scopedReview){
        this.http=Objects.requireNonNull(http);this.llm=llm;this.config=config;this.prompts=prompts;this.clock=clock;this.scopedReview=scopedReview;
        if(!llm.enabled()||!config.enabled())throw new IllegalArgumentException("Method enrichment requires explicit LLM/PDF activation");
    }
    private String prompt(){return scopedReview?NoticeMethodEnrichment.PROMPT_V3:NoticeMethodEnrichment.PROMPT;}
    public AssessmentExecutionManifest.ProviderStage configuration(){var p=prompts.require(prompt());return new AssessmentExecutionManifest.ProviderStage(llm.provider(),llm.model(),p.name(),p.checksum(),p.responseSchemaVersion());}
    public boolean scopedReview(){return scopedReview;}
    public Response recorded(Input input,ThreeStageAssessmentManifest manifest,LedgerCallAdapter ledger,LlmLedgerCommands.Attempt attempt,
                             JsonNode registration,String owner,int leaseSeconds){
        if(scopedReview)throw fail(Kind.VALIDATION);
        return execute(input,manifest,ledger,attempt,registration,owner,leaseSeconds,Response.class,this::parse,r->r.validate(input));
    }
    /** v2 only. The returned response is structurally validated; holds are decided by the server afterwards. */
    public ScopedResponse recordedScoped(Input input,ThreeStageAssessmentManifest manifest,LedgerCallAdapter ledger,LlmLedgerCommands.Attempt attempt,
                                         JsonNode registration,String owner,int leaseSeconds){
        if(!scopedReview)throw fail(Kind.VALIDATION);
        return execute(input,manifest,ledger,attempt,registration,owner,leaseSeconds,ScopedResponse.class,this::parseScoped,r->r.validate(input));
    }
    private <T> T execute(Input input,ThreeStageAssessmentManifest manifest,LedgerCallAdapter ledger,LlmLedgerCommands.Attempt attempt,
                          JsonNode registration,String owner,int leaseSeconds,Class<T> type,Function<String,T> parser,Consumer<T> validator){
        a509.sai42.analysis.llm.application.AssessmentTransactionGuard.requireOutside(Stage.EXTRACTION);
        if(!manifest.extraction().equals(configuration())||!input.documents().requestId().equals(attempt.requestId())
            ||!input.documents().analysisId().toString().equals(registration.path("analysisId").asString())
            ||!input.checksum().equals(registration.path("inputChecksum").asString())
            ||!manifest.checksum().equals(registration.path("manifestChecksum").asString())
            ||!"EXTRACTION".equals(registration.path("stage").asString()))throw fail(Kind.VALIDATION);
        var stored=ledger.storedCall(attempt,registration,Stage.EXTRACTION);
        if(stored.state()==LedgerCallAdapter.StoredState.VALIDATED){
            var result=json.treeToValue(stored.row().path("validated_result_json"),type);validator.accept(result);return result;
        }
        if(stored.state()==LedgerCallAdapter.StoredState.AWAITING_VALIDATION)throw fail(Kind.PLAN_NOT_READY);
        return ledger.executePrepared(attempt,registration,owner,leaseSeconds,Stage.EXTRACTION,store->{
            var wire=new AssessmentWireRecorder(store);String body=request(input);
            wire.beforeSend(new AssessmentWireRequest(attempt.requestId(),body,a509.sai42.common.idempotency.RequestHasher.sha256(body)),Stage.EXTRACTION);
            String envelope;
            try{
                var reply=http.post().uri(config.path()).contentType(MediaType.APPLICATION_JSON).header(HttpHeaders.AUTHORIZATION,"Bearer "+llm.apiKey())
                    .body(body.getBytes(StandardCharsets.UTF_8)).retrieve().toEntity(byte[].class);
                envelope=wire.received(attempt.requestId(),reply.getStatusCode().value(),reply.getBody(),Stage.EXTRACTION);
                if(reply.getStatusCode().value()!=200)throw fail(GmsChatCompletionClient.kind(reply.getStatusCode().value()));
            }catch(RestClientResponseException ex){wire.received(attempt.requestId(),ex.getStatusCode().value(),ex.getResponseBodyAsByteArray(),Stage.EXTRACTION);throw fail(GmsChatCompletionClient.kind(ex.getStatusCode().value()));}
            catch(ResourceAccessException ex){throw fail(Kind.TRANSPORT);}
            try{
                var root=json.readTree(envelope);
                if("incomplete".equals(root.path("status").asString()))throw fail(Kind.TRUNCATED);
                if(!"completed".equals(root.path("status").asString())||!llm.model().equals(root.path("model").asString()))throw fail(Kind.VALIDATION);
                var text=new StringBuilder();for(var item:root.path("output"))for(var part:item.path("content")){
                    if("refusal".equals(part.path("type").asString()))throw fail(Kind.REFUSED);
                    if("output_text".equals(part.path("type").asString()))text.append(part.path("text").asString());
                }
                var response=parser.apply(text.toString());validator.accept(response);
                return new LedgerCallAdapter.Validated<>(response,LlmLedgerCommands.ValidationStatus.VALIDATED,json.valueToTree(response),text.toString(),null);
            }catch(AssessmentFailure ex){throw ex;}catch(RuntimeException ex){throw fail(Kind.MALFORMED);}
        });
    }
    public String request(Input input){
        var docs=input.documents();if(docs.documents().size()>config.maxFiles())throw fail(Kind.BUDGET);
        long bytes=0;
        for(var doc:docs.documents()){
            if(doc.byteSize()>config.maxTotalBytes()-bytes)throw fail(Kind.BUDGET);bytes+=doc.byteSize();
            var validity=config.minimumUrlValidity().compareTo(llm.timeout())<0?llm.timeout():config.minimumUrlValidity();
            if(!config.allowedFileHosts().contains(doc.signedUrl().getHost())||doc.signedUrl().getPort()!=-1&&doc.signedUrl().getPort()!=443
                ||!doc.expiresAt().isAfter(clock.instant().plus(validity))||!"application/pdf".equals(doc.mimeType()))throw fail(Kind.VALIDATION);
        }
        var adopted=input.adopted();var anchors=adopted.evidence().byEntity();
        var metadata=new LinkedHashMap<String,Object>();metadata.put("requestId",docs.requestId());metadata.put("inputChecksum",input.checksum());
        metadata.put("documentManifestHash",docs.documentManifestHash());metadata.put("adoptionChecksum",adopted.checksum());
        metadata.put("source",a509.sai42.analysis.llm.application.AdoptedNoticePreparation.VERSION);
        metadata.put("documentManifest",docs.documents().stream().map(AssessmentDocument::identity).toList());
        metadata.put("targets",adopted.methodTargets().stream().map(c->{
            var target=new LinkedHashMap<String,Object>();target.put("criterionId",c.criterionId());target.put("title",c.title());target.put("detail",c.detail());
            target.put("scoringMethodText",c.scoringMethodText());target.put("anchors",anchors.get(c.criterionId()));return target;
        }).toList());
        if(scopedReview){
            // Review needs every adopted identifier the model may name. Values are adopted facts, never model-owned.
            metadata.put("eligibilityRules",adopted.fixed().eligibilityRules().stream().map(r->{
                var rule=new LinkedHashMap<String,Object>();rule.put("ruleId",r.ruleId());rule.put("parentRuleId",r.parentRuleId());rule.put("kind",r.kind());
                rule.put("logicalOperator",r.logicalOperator());rule.put("mandatory",r.mandatory());rule.put("requirement",r.requirement());
                rule.put("anchors",anchors.getOrDefault(r.ruleId(),List.of()));return rule;
            }).toList());
            metadata.put("criteria",adopted.fixed().criteria().stream().map(c->{
                var criterion=new LinkedHashMap<String,Object>();criterion.put("criterionId",c.criterionId());criterion.put("parentId",c.parentId());
                criterion.put("evaluationStage",c.evaluationStage());criterion.put("title",c.title());criterion.put("officialPoints",c.officialPoints());
                criterion.put("unit",c.unit());criterion.put("anchors",anchors.getOrDefault(c.criterionId(),List.of()));return criterion;
            }).toList());
            metadata.put("tasks",adopted.fixed().tasks().stream().map(t->{
                var task=new LinkedHashMap<String,Object>();task.put("taskId",t.taskId());task.put("purpose",t.purpose());
                task.put("anchors",anchors.getOrDefault(t.taskId(),List.of()));return task;
            }).toList());
        }
        var content=new ArrayList<Object>();content.add(Map.of("type","input_text","text","### JSON DATA\n"+CanonicalHashing.canonicalJson(metadata)));
        docs.documents().forEach(doc->content.add(Map.of("type","input_file","file_url",doc.signedUrl().toASCIIString())));
        var body=Map.of("model",llm.model(),"instructions",prompts.require(prompt()).text(),"input",List.of(Map.of("role","user","content",content)),
            "max_output_tokens",Math.min(llm.maxOutputTokens(),scopedReview?16384:8192),"text",Map.of("format",Map.of("type","json_object")),"store",false);
        String result=CanonicalHashing.canonicalJson(body);if(result.length()>llm.maxRequestChars())throw fail(Kind.BUDGET);return result;
    }
    public Response parse(String text){
        try{
            var root=json.readTree(text);requireKeys(root,Set.of("requestId","inputChecksum","documentManifestHash","adoptionChecksum","methods"));
            requireMethods(root.path("methods"));
            return json.treeToValue(root,Response.class);
        }catch(AssessmentFailure ex){throw ex;}catch(RuntimeException ex){throw fail(Kind.MALFORMED);}
    }
    public ScopedResponse parseScoped(String text){
        try{
            var root=json.readTree(text);
            requireKeys(root,Set.of("requestId","inputChecksum","documentManifestHash","adoptionChecksum","documents","unresolved","methods","review"));
            requireMethods(root.path("methods"));
            if(!root.path("documents").isArray()||!root.path("unresolved").isArray())throw fail(Kind.MALFORMED);
            for(var doc:root.path("documents"))requireKeys(doc,Set.of("documentId","status","reason"));
            for(var item:root.path("unresolved"))if(!item.isString())throw fail(Kind.MALFORMED);
            var review=root.path("review");requireKeys(review,Set.of("issues","processingNotes"));
            if(!review.path("issues").isArray()||!review.path("processingNotes").isArray())throw fail(Kind.MALFORMED);
            for(var issue:review.path("issues")){
                requireKeys(issue,Set.of("issueId","reason","scope","candidateIds","detail","citations"));
                if(!issue.path("candidateIds").isArray()||!issue.path("citations").isArray())throw fail(Kind.MALFORMED);
                for(var id:issue.path("candidateIds"))if(!id.isString())throw fail(Kind.MALFORMED);
                for(var citation:issue.path("citations"))requireKeys(citation,Set.of("documentId","page","location","quote"));
            }
            return json.treeToValue(root,ScopedResponse.class);
        }catch(AssessmentFailure ex){throw ex;}catch(RuntimeException ex){throw fail(Kind.MALFORMED);}
    }
    private static void requireMethods(JsonNode methods){
        if(!methods.isArray())throw fail(Kind.MALFORMED);
        for(var item:methods){requireKeys(item,Set.of("criterionId","method","reason","citations"));if(!item.path("citations").isArray())throw fail(Kind.MALFORMED);
            for(var citation:item.path("citations"))requireKeys(citation,Set.of("spanId","quote","page"));}
    }
    private static void requireKeys(JsonNode node,Set<String> keys){if(!node.isObject()||!new HashSet<>(node.propertyNames()).equals(keys))throw fail(Kind.MALFORMED);}
    private static AssessmentFailure fail(Kind kind){return new AssessmentFailure(Stage.EXTRACTION,kind,"Notice method enrichment could not be validated; automatic retry is prohibited");}
}
