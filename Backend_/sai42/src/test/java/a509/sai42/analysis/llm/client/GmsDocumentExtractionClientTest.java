package a509.sai42.analysis.llm.client;

import java.net.URI;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.*;
import a509.sai42.analysis.llm.persistence.AssessmentWireStore;
import a509.sai42.analysis.llm.persistence.LedgerCallAdapter;
import a509.sai42.analysis.llm.persistence.LlmLedgerCommands;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.idempotency.RequestHasher;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class GmsDocumentExtractionClientTest {
    @Test void directExtractionInsideTransactionStopsBeforeWireAndNetwork() {
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThrows(AssessmentFailure.class,()->client.extract(input("bucket.test",clock.instant().plusSeconds(300))));
            verifyNoInteractions(wire);server.verify();
        } finally { org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false); }
    }
    @Test void configurationUsesCurrentExtractionPromptWithoutChangingResponseSchema() {
        var configuration=client.configuration();
        assertEquals("extraction-v4",configuration.promptVersion());
        assertEquals("extraction-response-v2",configuration.responseSchemaVersion());
        assertEquals(new AssessmentPromptRegistry().require("extraction-v4").checksum(),configuration.promptChecksum());
    }
    @Test void scopedWireContractPreservesIssueScopeAndArchiveWithoutRetry() {
        var prompts=new AssessmentPromptRegistry(new org.springframework.mock.env.MockEnvironment().withProperty("sai42.analysis.llm.extraction.scoped-review-enabled","true"));
        var scopedClient=new GmsDocumentExtractionClient(builder.baseUrl("https://gms.test").build(),props,config,prompts,wire,clock);
        var input=input("bucket.test",clock.instant().plusSeconds(300));String doc=input.documents().getFirst().documentId().toString();
        String content="""
            {"schemaVersion":"extraction-response-v4-scoped","requestId":"%s","documentManifestHash":"%s",
            "documentReadStatus":[{"documentId":"%s","status":"COMPLETE","reason":null}],
            "eligibilityCandidates":[{"candidateId":"elig-1","parentId":null,"title":"조건","detail":"원문 충돌","originalPoints":null,"unit":null,"method":null,
            "noticeCitations":[{"documentId":"%s","page":1,"location":"조건","quote":"조건 A"}]}],
            "officialCriteria":[],"officialBonusCriteria":[],"taskCandidates":[],"extractionCoverage":[],"unresolvedItems":[],
            "reviewItems":[{"issueId":"source-1","reason":"SOURCE_CONFLICT","scope":"ELIGIBILITY","candidateIds":["elig-1"],"detail":"원문 간 기준 차이",
            "noticeCitations":[{"documentId":"%s","page":1,"location":"조건","quote":"조건 A"}]}],"processingNotes":[]}
            """.formatted(input.requestId(),input.documentManifestHash(),doc,doc,doc);
        String raw="{\"id\":\"scoped-response\",\"status\":\"completed\",\"model\":\"model-test\",\"output\":[{\"content\":[{\"type\":\"output_text\",\"text\":"+new tools.jackson.databind.json.JsonMapper().writeValueAsString(content)+"}]}]}";
        server.expect(requestTo("https://gms.test/v1/responses")).andRespond(withSuccess(raw,MediaType.APPLICATION_JSON));
        var outcome=scopedClient.extract(input);assertEquals("extraction-v6",outcome.promptVersion());assertEquals(content,outcome.content());
        assertEquals(ExtractionReview.Scope.ELIGIBILITY,outcome.response().review().issues().getFirst().scope());
        assertEquals(a509.sai42.analysis.llm.application.DocumentExtractionResponseValidator.Verdict.SCOPED_REVIEW,
            new a509.sai42.analysis.llm.application.DocumentExtractionResponseValidator().validate(input,outcome.response()));
        verify(wire).received(input.requestId(),200,raw);server.verify();
    }
    RestClient.Builder builder=RestClient.builder(); MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();
    AssessmentWireStore wire=mock(AssessmentWireStore.class,org.mockito.Mockito.CALLS_REAL_METHODS);
    Clock clock=Clock.fixed(Instant.parse("2026-11-03T00:00:00Z"),ZoneOffset.UTC);
    LlmAssessmentProperties props=new LlmAssessmentProperties(true,"https://gms.test","/v1/chat/completions","secret","model-test",Duration.ofSeconds(5),256,120000,20,20,"GMS");
    GmsExtractionProperties config=new GmsExtractionProperties(true,"/v1/responses",5,1000,Duration.ofMinutes(2),Set.of("bucket.test"));
    GmsDocumentExtractionClient client=new GmsDocumentExtractionClient(builder.baseUrl("https://gms.test").build(),props,config,new AssessmentPromptRegistry(),wire,clock);
    DocumentExtractionInput input(String host,Instant expires) {
        UUID version=UUID.randomUUID();return new DocumentExtractionInput(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),DataBasis.PUBLIC_ONLY,
            UUID.randomUUID(),version,
            List.of(new AssessmentDocument(UUID.randomUUID(),version,"RFP","a".repeat(64),10,"application/pdf",URI.create("https://"+host+"/file?signature=private"),expires)));
    }
    @Test void sendsSignedFileUrlsOnlyToResponsesAndArchivesExactWire() {
        var input=input("bucket.test",clock.instant().plusSeconds(300));
        String content="{\"requestId\":\""+input.requestId()+"\",\"documentManifestHash\":\""+input.documentManifestHash()+"\",\"documentReadStatus\":[],\"eligibilityCandidates\":[],\"officialCriteria\":[],\"officialBonusCriteria\":[],\"taskCandidates\":[],\"extractionCoverage\":[],\"unresolvedItems\":[]}";
        String raw="{\"id\":\"response-1\",\"status\":\"completed\",\"model\":\"model-test\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":"+new tools.jackson.databind.json.JsonMapper().writeValueAsString(content)+"}]}]}";
        server.expect(requestTo("https://gms.test/v1/responses")).andExpect(method(HttpMethod.POST)).andExpect(header("Authorization","Bearer secret"))
            .andExpect(jsonPath("$.input[0].content[1].type").value("input_file"))
            .andExpect(jsonPath("$.input[0].content[1].file_url").value("https://bucket.test/file?signature=private"))
            .andExpect(jsonPath("$.input[0].content[0].type").value("input_text")).andExpect(jsonPath("$.store").value(false))
            .andExpect(jsonPath("$.input[0].content[0].text").value(org.hamcrest.Matchers.matchesPattern("(?is).*\\bjson\\b.*")))
            .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("companyJson"))))
            .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("personnelAssessment"))))
            .andRespond(withSuccess(raw,MediaType.APPLICATION_JSON));
        var outcome=client.extract(input);assertEquals("response-1",outcome.providerRequestId());assertEquals(raw,outcome.providerEnvelope());
        assertEquals(RequestHasher.sha256(outcome.exactRequest()),outcome.requestSha256());
        var order=inOrder(wire);order.verify(wire).beforeSend(eq(input.requestId()),eq(outcome.exactRequest()),eq(outcome.requestSha256()));
        order.verify(wire).received(input.requestId(),200,raw);server.verify();
    }
    /** 리다이렉트를 따르지 않아 3xx가 그대로 오면, 본문이 정상 완료 형태여도 원문만 보관하고 거절한다. */
    @Test void nonOkStatusWithCompletedEnvelopeIsArchivedThenRejected() {
        for(HttpStatus status:new HttpStatus[]{HttpStatus.TEMPORARY_REDIRECT,HttpStatus.PERMANENT_REDIRECT,HttpStatus.ACCEPTED}) {
            var input=input("bucket.test",clock.instant().plusSeconds(300));
            String content="{\"requestId\":\""+input.requestId()+"\",\"documentManifestHash\":\""+input.documentManifestHash()+"\",\"documentReadStatus\":[],\"eligibilityCandidates\":[],\"officialCriteria\":[],\"officialBonusCriteria\":[],\"taskCandidates\":[],\"extractionCoverage\":[],\"unresolvedItems\":[]}";
            String raw="{\"id\":\"response-1\",\"status\":\"completed\",\"model\":\"model-test\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":"+new tools.jackson.databind.json.JsonMapper().writeValueAsString(content)+"}]}]}";
            server.reset();
            server.expect(requestTo("https://gms.test/v1/responses")).andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(raw));
            assertEquals(GmsChatCompletionClient.kind(status.value()),assertThrows(AssessmentFailure.class,()->client.extract(input)).kind());
            verify(wire).received(input.requestId(),status.value(),raw);server.verify();
        }
    }
    @Test void malformedEnvelopeAndHttpErrorsAreArchivedWithoutRetry() {
        var input=input("bucket.test",clock.instant().plusSeconds(300));
        server.expect(requestTo("https://gms.test/v1/responses")).andRespond(withSuccess("not-json",MediaType.APPLICATION_JSON));
        assertEquals(AssessmentFailure.Kind.MALFORMED,assertThrows(AssessmentFailure.class,()->client.extract(input)).kind());
        verify(wire).received(input.requestId(),200,"not-json");
        server.reset();server.expect(requestTo("https://gms.test/v1/responses")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("private error"));
        assertEquals(AssessmentFailure.Kind.RATE_LIMITED,assertThrows(AssessmentFailure.class,()->client.extract(input)).kind());
        verify(wire).received(input.requestId(),429,"private error");server.verify();
    }
    @Test void defaultMaxFilesIsTwenty() {
        assertEquals(20,new GmsExtractionProperties(false,null,0,0,null,null).maxFiles());
    }
    @Test void expiryAndUnknownHostFailBeforeWireOrHttp() {
        assertThrows(AssessmentFailure.class,()->client.extract(input("bucket.test",clock.instant().plusSeconds(30))));
        assertThrows(AssessmentFailure.class,()->client.extract(input("evil.test",clock.instant().plusSeconds(300))));
        verifyNoInteractions(wire);server.verify();
    }
    @Test void mandatoryRequestStorageFailurePreventsPaidCall() {
        doThrow(new IllegalStateException("store unavailable")).when(wire).beforeSend(any(),any(),any());
        var failure=assertThrows(AssessmentFailure.class,()->client.extract(input("bucket.test",clock.instant().plusSeconds(300))));
        assertFalse(failure.toString().contains("store unavailable"));server.verify();
    }
    @Test void recordedExtractionUsesOnlyTheScopedLedgerAndRejectsCapturedHttpFailure() {
        var input=input("bucket.test",clock.instant().plusSeconds(300));
        var commands=mock(LlmLedgerCommands.class);
        var attempt=new LlmLedgerCommands.Attempt(input.requestId(),1);
        var claim=new LlmLedgerCommands.Claim(attempt,UUID.randomUUID(),1);
        var registration=new tools.jackson.databind.json.JsonMapper().createObjectNode()
            .put("analysisId",input.analysisId().toString()).put("inputChecksum",input.checksum()).put("stage","EXTRACTION");
        when(commands.claim(attempt,"worker",30)).thenReturn(claim);
        server.expect(requestTo("https://gms.test/v1/responses")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("retry later"));

        var error=assertThrows(AssessmentFailure.class,()->client.extractRecorded(
            input,new LedgerCallAdapter(commands,1024),attempt,registration,"worker",30));

        assertEquals(AssessmentFailure.Kind.RATE_LIMITED,error.kind());
        var order=inOrder(commands);
        order.verify(commands).registerCall(attempt,registration);
        order.verify(commands).claim(attempt,"worker",30);
        order.verify(commands).prepareSend(eq(claim),any());
        order.verify(commands).receive(claim,"retry later".getBytes(java.nio.charset.StandardCharsets.UTF_8),true,11);
        order.verify(commands).validate(claim,LlmLedgerCommands.ValidationStatus.REJECTED,null,null,"RATE_LIMITED");
        verifyNoInteractions(wire);
        server.verify();
    }
    @Test void incompleteRefusalAndModelMismatchAreNeverAnswers() {
        var input=input("bucket.test",clock.instant().plusSeconds(300));
        for(String raw:List.of("{\"status\":\"incomplete\"}","{\"status\":\"completed\",\"model\":\"other\"}",
            "{\"status\":\"completed\",\"model\":\"model-test\",\"output\":[{\"content\":[{\"type\":\"refusal\"}]}]}")) {
            server.reset();server.expect(requestTo("https://gms.test/v1/responses")).andRespond(withSuccess(raw,MediaType.APPLICATION_JSON));
            assertThrows(AssessmentFailure.class,()->client.extract(input));server.verify();
        }
    }

    @Test void boundExtractionDoesNotSendWhenPreparationFailsOrOutcomeIsUnknown() {
        var input=input("bucket.test",clock.instant().plusSeconds(300));
        var mapper = new tools.jackson.databind.json.JsonMapper();
        var provider = client.configuration();
        var manifest = new ThreeStageAssessmentManifest(provider,
            a509.sai42.analysis.llm.AssessmentFixtures.manifest(), "personnel-test");
        var attempt = new LlmLedgerCommands.Attempt(input.requestId(),1);
        var claim = new LlmLedgerCommands.Claim(attempt,UUID.randomUUID(),1);
        var registration = mapper.createObjectNode().put("analysisId",input.analysisId().toString())
            .put("inputChecksum",input.checksum()).put("stage","EXTRACTION").put("manifestChecksum",manifest.checksum());
        var row = mapper.createObjectNode().put("analysis_id",input.analysisId().toString())
            .put("input_checksum",input.checksum()).put("stage","EXTRACTION").put("manifest_checksum",manifest.checksum())
            .put("transport_status","PREPARED");
        var commands = mock(LlmLedgerCommands.class);
        UUID rowId = UUID.randomUUID();
        when(commands.registerCall(attempt,registration)).thenReturn(rowId);
        when(commands.readCall(rowId,attempt)).thenReturn(row);
        when(commands.claim(attempt,"worker",30)).thenReturn(claim);
        doThrow(new IllegalStateException("commit failed")).when(commands).prepareSend(eq(claim),any());
        var recorded = client.recordedExtraction(new LedgerCallAdapter(commands,1024),attempt,registration,"worker",30);

        assertThrows(AssessmentFailure.class,()->recorded.extract(input,manifest));
        verify(commands).prepareSend(eq(claim),any());
        row.put("transport_status","UNKNOWN");
        assertEquals(AssessmentFailure.Kind.PLAN_NOT_READY,
            assertThrows(AssessmentFailure.class,()->recorded.extract(input,manifest)).kind());
        verify(commands).claim(attempt,"worker",30);
        verify(commands,never()).receive(any(),any(),anyBoolean(),anyLong());
        var response = new DocumentExtractionResponse(input.requestId(), input.documentManifestHash(),
            List.of(), List.of(), List.of(), List.of());
        row.put("transport_status","RECEIVED").put("validation_status","VALIDATED")
            .put("response_capture_complete",true).set("validated_result_json",mapper.valueToTree(response));
        var reused = recorded.extract(input,manifest);
        assertTrue(reused.reused());
        assertEquals(response,reused.response());
        verify(commands).claim(attempt,"worker",30);
        verifyNoInteractions(wire);
        server.verify();
    }
}
