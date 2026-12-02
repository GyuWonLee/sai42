package a509.sai42.analysis.llm.client;

import java.time.Clock;
import java.util.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.client.*;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.application.DocumentExtractionResponseParser;
import a509.sai42.analysis.llm.application.DocumentExtractionResponseValidator;
import a509.sai42.analysis.llm.application.ThreeStageAssessmentService;
import a509.sai42.analysis.llm.config.*;
import a509.sai42.analysis.llm.persistence.AssessmentWireStore;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import tools.jackson.databind.JsonNode;
import a509.sai42.analysis.llm.client.wire.*;
import java.nio.charset.StandardCharsets;
import static a509.sai42.analysis.llm.api.AssessmentFailure.*;

@Component
@ConditionalOnProperty(name="sai42.analysis.llm.extraction.enabled",havingValue="true")
public final class GmsDocumentExtractionClient implements DocumentExtractionProvider {
    private final RestClient http; private final LlmAssessmentProperties llm; private final GmsExtractionProperties config;
    private final AssessmentPromptRegistry prompts;private final AssessmentWireRecorder wire;private final Clock clock;
    @Autowired
    public GmsDocumentExtractionClient(RestClient.Builder builder,LlmAssessmentProperties llm,GmsExtractionProperties config,
                                       AssessmentPromptRegistry prompts,AssessmentWireStore wire) {
        // 유료 POST는 리다이렉트를 따라가지 않는다(같은 본문 재송신 방지, PaidCallHttp)
        this(builder.requestFactory(PaidCallHttp.requestFactory(llm.timeout(),llm.timeout())).baseUrl(llm.baseUrl()).build(),
            llm,config,prompts,wire,Clock.systemUTC());
    }
    public GmsDocumentExtractionClient(RestClient http,LlmAssessmentProperties llm,GmsExtractionProperties config,
                                       AssessmentPromptRegistry prompts,AssessmentWireStore wire,Clock clock) {
        this.http=Objects.requireNonNull(http);this.llm=Objects.requireNonNull(llm);this.config=Objects.requireNonNull(config);
        this.prompts=Objects.requireNonNull(prompts);this.wire=new AssessmentWireRecorder(wire);this.clock=Objects.requireNonNull(clock);
        if(!llm.enabled() || !config.enabled()) throw new IllegalArgumentException("Extraction requires explicit activation");
    }
    @Override public AssessmentExecutionManifest.ProviderStage configuration() {
        var prompt=prompts.extraction();
        return new AssessmentExecutionManifest.ProviderStage(llm.provider(),llm.model(),prompt.name(),prompt.checksum(),prompt.responseSchemaVersion());
    }
    @Override public Outcome extract(DocumentExtractionInput input) {
        return extract(input,wire);
    }

    /** An explicitly bound worker uses the registered CALL for its only wire capture and validation. */
    public Outcome extractRecorded(DocumentExtractionInput input,LedgerCallAdapter ledger,
                                   LlmLedgerCommands.Attempt attempt,JsonNode registration,String owner,int leaseSeconds) {
        requireRegistration(input, attempt, registration);
        return ledger.execute(attempt,registration,owner,leaseSeconds,Stage.EXTRACTION,scopedWire ->
            validate(input, extract(input,new AssessmentWireRecorder(scopedWire))));
    }

    /** Binds one persisted attempt. A review or recovery hold never creates another attempt. */
    public ThreeStageAssessmentService.RecordedExtraction recordedExtraction(LedgerCallAdapter ledger,
            LlmLedgerCommands.Attempt attempt, JsonNode registration, String owner, int leaseSeconds) {
        var fixedRegistration = registration.deepCopy();
        return (input, manifest) -> {
            requireRegistration(input, attempt, fixedRegistration);
            if (!manifest.checksum().equals(fixedRegistration.path("manifestChecksum").asString())
                || !manifest.extraction().equals(configuration())) {
                throw fail(Kind.VALIDATION,"Recorded extraction manifest differs");
            }
            return ledger.extract(attempt, fixedRegistration, owner, leaseSeconds, input.analysisId(),
                input.checksum(), manifest.checksum(), scopedWire -> {
                    var validated = validate(input, extract(input, new AssessmentWireRecorder(scopedWire)));
                    return new LedgerCallAdapter.Validated<>(validated.value().response(), validated.status(),
                        validated.result(), validated.modelContent(), validated.failureKind());
                });
        };
    }

    /**
     * 운영 경로(11-11): 추출 입력 체크섬은 문서를 모은 뒤에야 정해지므로, 추출 직전에 {@code resolver}가 입력·실행 구성으로
     * 원장 CALL(시도·등록값)을 정한다. 나머지는 고정 등록값 경로와 같다.
     */
    public ThreeStageAssessmentService.RecordedExtraction recordedExtraction(LedgerCallAdapter ledger,
            java.util.function.BiFunction<DocumentExtractionInput, a509.sai42.analysis.llm.api.ThreeStageAssessmentManifest,
                LedgerRecordedChatCalls.Call> resolver, String owner, int leaseSeconds) {
        java.util.Objects.requireNonNull(resolver);
        return (input, manifest) -> {
            var call = resolver.apply(input, manifest);
            if (call == null) throw fail(Kind.VALIDATION, "No ledger CALL for the extraction");
            return recordedExtraction(ledger, call.attempt(), call.registration(), owner, leaseSeconds).extract(input, manifest);
        };
    }

    private void requireRegistration(DocumentExtractionInput input,LlmLedgerCommands.Attempt attempt,JsonNode registration) {
        if(!input.requestId().equals(attempt.requestId())
            || !input.analysisId().toString().equals(registration.path("analysisId").asString())
            || !input.checksum().equals(registration.path("inputChecksum").asString())
            || !"EXTRACTION".equals(registration.path("stage").asString())) {
            throw fail(Kind.VALIDATION,"Extraction does not match its registered CALL");
        }
    }

    private LedgerCallAdapter.Validated<Outcome> validate(DocumentExtractionInput input, Outcome outcome) {
        var verdict = new DocumentExtractionResponseValidator().validate(input, outcome.response());
        var status = verdict == DocumentExtractionResponseValidator.Verdict.REVIEW_REQUIRED
            ? LlmLedgerCommands.ValidationStatus.REVIEW_REQUIRED : LlmLedgerCommands.ValidationStatus.VALIDATED;
        return new LedgerCallAdapter.Validated<>(outcome,status,new JsonMapper().valueToTree(outcome.response()),outcome.content(),null);
    }

    private Outcome extract(DocumentExtractionInput input,AssessmentWireRecorder wire) {
        a509.sai42.analysis.llm.application.AssessmentTransactionGuard.requireOutside(Stage.EXTRACTION);
        var template=prompts.extraction();
        if(input.documents().size()>config.maxFiles()) throw fail(Kind.BUDGET,"Too many extraction documents");
        long bytes=0;
        for(var doc:input.documents()) {
            if(doc.byteSize()>config.maxTotalBytes()-bytes) throw fail(Kind.BUDGET,"Extraction document bytes exceed budget");bytes+=doc.byteSize();
            if(!config.allowedFileHosts().contains(doc.signedUrl().getHost()) || doc.signedUrl().getPort()!=-1 && doc.signedUrl().getPort()!=443)
                throw fail(Kind.VALIDATION,"File host is outside the configured storage contract");
            var minimum=config.minimumUrlValidity().compareTo(llm.timeout())<0?llm.timeout():config.minimumUrlValidity();
            if(!doc.expiresAt().isAfter(clock.instant().plus(minimum))) throw fail(Kind.VALIDATION,"File URL expires too soon");
            if(!"application/pdf".equals(doc.mimeType())) throw fail(Kind.VALIDATION,"Initial extraction contract accepts PDF only");
        }
        var body=new GmsExtractionRequestMapper().map(input,llm.model(),template.text(),llm.maxOutputTokens());
        if(body.json().length()>llm.maxRequestChars()) throw fail(Kind.BUDGET,"Extraction request exceeds character budget");
        wire.beforeSend(new AssessmentWireRequest(input.requestId(),body.json(),body.sha256()),Stage.EXTRACTION);
        String raw;
        try {
            var response=http.post().uri(config.path()).contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.AUTHORIZATION,"Bearer "+llm.apiKey()).body(body.json().getBytes(StandardCharsets.UTF_8)).retrieve().toEntity(byte[].class);
            int status=response.getStatusCode().value();
            raw=wire.received(input.requestId(),status,response.getBody(),Stage.EXTRACTION);
            // 리다이렉트를 따르지 않아 3xx도 여기로 온다. 원문은 위에서 보관하고, 200이 아니면 본문이 정상 형태여도 거절한다
            if(status!=200) throw fail(GmsChatCompletionClient.kind(status),"Extraction provider returned HTTP "+status);
        } catch(RestClientResponseException ex) {
            wire.received(input.requestId(),ex.getStatusCode().value(),ex.getResponseBodyAsByteArray(),Stage.EXTRACTION);
            throw fail(GmsChatCompletionClient.kind(ex.getStatusCode().value()),"Extraction provider returned HTTP "+ex.getStatusCode().value());
        } catch(ResourceAccessException ex) { throw fail(Kind.TRANSPORT,"Extraction provider outcome is unknown"); }
        try {
            var root=new JsonMapper().readTree(raw==null?"":raw);
            if("incomplete".equals(root.path("status").asString())) throw fail(Kind.TRUNCATED,"Extraction response incomplete");
            if(!"completed".equals(root.path("status").asString())) throw fail(Kind.PROVIDER_REJECTED,"Extraction response not completed");
            String model=root.path("model").asString(null);
            if(!llm.model().equals(model)) throw fail(Kind.VALIDATION,"Extraction reported model mismatch");
            StringBuilder text=new StringBuilder();
            for(var output:root.path("output")) for(var part:output.path("content")) {
                if("refusal".equals(part.path("type").asString())) throw fail(Kind.REFUSED,"Extraction provider refused");
                if("output_text".equals(part.path("type").asString())) text.append(part.path("text").asString(""));
            }
            if(text.isEmpty()) throw fail(Kind.MALFORMED,"Extraction has no model content");
            var response=a509.sai42.analysis.llm.application.CompactExtractionResponseParser.SCHEMA.equals(template.responseSchemaVersion())
                ?new a509.sai42.analysis.llm.application.CompactExtractionResponseParser().parse(text.toString(),input)
                :a509.sai42.analysis.llm.api.ExtractionReview.SCHEMA.equals(template.responseSchemaVersion())
                    ?new DocumentExtractionResponseParser().parseScoped(text.toString())
                    :new DocumentExtractionResponseParser().parse(text.toString());
            return new Outcome(response,body.json(),body.sha256(),raw,text.toString(),root.path("id").asString(null),model,template.name());
        } catch(AssessmentFailure ex) { throw ex; } catch(RuntimeException ex) { throw fail(Kind.MALFORMED,"Invalid extraction provider response"); }
    }
    private static AssessmentFailure fail(Kind kind,String message) { return new AssessmentFailure(Stage.EXTRACTION,kind,message); }
}
