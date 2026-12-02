package a509.sai42.analysis.llm.client;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.input.PersonnelCountSelector;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.*;
import a509.sai42.analysis.llm.persistence.*;
import static a509.sai42.analysis.llm.AdoptedNoticeFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class GmsNoticeMethodClientTest {
    final JsonMapper json=new JsonMapper();final RestClient.Builder builder=RestClient.builder();
    final MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();
    final LlmAssessmentProperties props=new LlmAssessmentProperties(true,"https://gms.test","/chat/completions","secret","test-model",Duration.ofSeconds(60),65536,120000,20,20,"GMS");
    final GmsNoticeMethodClient client=new GmsNoticeMethodClient(builder.baseUrl("https://gms.test").build(),props,
        new GmsExtractionProperties(true,"/responses",20,100000,Duration.ofMinutes(2),Set.of("bucket.test")),new AssessmentPromptRegistry(),Clock.fixed(Instant.parse("2026-11-14T00:00:00Z"),ZoneOffset.UTC));
    final GmsNoticeMethodClient scoped=new GmsNoticeMethodClient(RestClient.builder().baseUrl("https://gms.test").build(),props,
        new GmsExtractionProperties(true,"/responses",20,100000,Duration.ofMinutes(2),Set.of("bucket.test")),new AssessmentPromptRegistry(),Clock.fixed(Instant.parse("2026-11-14T00:00:00Z"),ZoneOffset.UTC),true);
    NoticeMethodEnrichment.ScopedResponse scopedResponse(NoticeMethodEnrichment.Input in){
        var issue=new ExtractionReview.Issue("i1",ExtractionReview.Reason.SOURCE_CONFLICT,ExtractionReview.Scope.ELIGIBILITY,List.of(RULE.toString()),"문서 간 기준이 다르다",
            List.of(new DocumentExtractionResponse.Citation(DOC,3,"표 1","기준 A")));
        return new NoticeMethodEnrichment.ScopedResponse(in.documents().requestId(),in.checksum(),in.documents().documentManifestHash(),in.adopted().checksum(),
            List.of(new DocumentExtractionResponse.DocumentRead(DOC,DocumentExtractionResponse.ReadStatus.COMPLETE,"")),List.of(),response(in).methods(),new ExtractionReview(List.of(issue),List.of()));
    }
    @Test void scopedReviewIsASeparateDefaultOffVersion(){
        assertEquals("notice-methods-v3",scoped.configuration().promptVersion());assertEquals("notice-methods-response-v2-scoped",scoped.configuration().responseSchemaVersion());
        assertNotEquals(client.configuration().promptChecksum(),scoped.configuration().promptChecksum());assertFalse(client.scopedReview());assertTrue(scoped.scopedReview());
    }
    @Test void scopedRequestNamesAdoptedIdentifiersButNoCompanyFacts(){
        var in=input();var wire=json.readTree(scoped.request(in));assertEquals(16384,wire.path("max_output_tokens").asInt());
        String metadata=wire.path("input").get(0).path("content").get(0).path("text").asString();var data=json.readTree(metadata.substring(metadata.indexOf('{')));
        assertEquals(RULE.toString(),data.path("eligibilityRules").get(0).path("ruleId").asString());assertEquals(3,data.path("criteria").size());
        assertEquals(TASK.toString(),data.path("tasks").get(0).path("taskId").asString());assertEquals(1,data.path("targets").size());assertFalse(data.has("company"));
        // v1 bytes are untouched by the v2 option.
        String v1=json.readTree(client.request(in)).path("input").get(0).path("content").get(0).path("text").asString();
        assertFalse(json.readTree(v1.substring(v1.indexOf('{'))).has("criteria"));
    }
    @Test void scopedParserRejectsExtraOrMissingKeysAndRoundTrips(){
        var in=input();String text=json.writeValueAsString(scopedResponse(in));
        assertEquals(scopedResponse(in),scoped.parseScoped(text));
        var root=(tools.jackson.databind.node.ObjectNode)json.readTree(text);root.put("score",90);String extra=json.writeValueAsString(root);
        assertThrows(AssessmentFailure.class,()->scoped.parseScoped(extra));
        root=(tools.jackson.databind.node.ObjectNode)json.readTree(text);((tools.jackson.databind.node.ObjectNode)root.path("review").path("issues").get(0)).put("satisfied",true);
        String altered=json.writeValueAsString(root);assertThrows(AssessmentFailure.class,()->scoped.parseScoped(altered));
        root=(tools.jackson.databind.node.ObjectNode)json.readTree(text);root.remove("documents");String missing=json.writeValueAsString(root);
        assertThrows(AssessmentFailure.class,()->scoped.parseScoped(missing));
        assertThrows(AssessmentFailure.class,()->client.parseScoped(json.writeValueAsString(response(in))));
    }
    @Test void storedScopedResponseIsRecheckedAndVersionsCannotBeMixed(){
        var in=input();var expected=scopedResponse(in);var manifest=new ThreeStageAssessmentManifest(scoped.configuration(),a509.sai42.analysis.llm.AssessmentFixtures.manifest(),PersonnelCountSelector.VERSION);
        var registration=json.createObjectNode().put("analysisId",in.documents().analysisId().toString()).put("inputChecksum",in.checksum()).put("manifestChecksum",manifest.checksum()).put("stage","EXTRACTION");
        var attempt=new LlmLedgerCommands.Attempt(in.documents().requestId(),1);var ledger=mock(LedgerCallAdapter.class);
        var row=json.createObjectNode();row.set("validated_result_json",json.valueToTree(expected));
        when(ledger.storedCall(attempt,registration,AssessmentFailure.Stage.EXTRACTION)).thenReturn(new LedgerCallAdapter.StoredCall(LedgerCallAdapter.StoredState.VALIDATED,row));
        assertEquals(expected,scoped.recordedScoped(in,manifest,ledger,attempt,registration,"worker",900));
        assertThrows(AssessmentFailure.class,()->scoped.recorded(in,manifest,ledger,attempt,registration,"worker",900));
        assertThrows(AssessmentFailure.class,()->client.recordedScoped(in,manifest,ledger,attempt,registration,"worker",900));
        verify(ledger,never()).executePrepared(any(),any(),anyString(),anyInt(),any(),any());
    }
    @Test void dedicatedManifestDoesNotPretendToBeFullExtraction(){assertEquals("notice-methods-v1",client.configuration().promptVersion());assertEquals("notice-methods-response-v1",client.configuration().responseSchemaVersion());assertNotEquals(new AssessmentPromptRegistry().extraction().checksum(),client.configuration().promptChecksum());}
    @Test void sendsOnlyPDFsAndAdoptedMethodTargetsWithoutCompanyOrTaskRegeneration(){var in=input();var wire=json.readTree(client.request(in));assertEquals(8192,wire.path("max_output_tokens").asInt());assertFalse(wire.path("store").asBoolean());var content=wire.path("input").get(0).path("content");assertEquals(2,content.size());assertEquals("input_file",content.get(1).path("type").asString());String metadata=content.get(0).path("text").asString();assertTrue(metadata.startsWith("### JSON DATA"));var data=json.readTree(metadata.substring(metadata.indexOf('{')));assertEquals(in.checksum(),data.path("inputChecksum").asString());assertEquals(1,data.path("targets").size());assertEquals(LEAF.toString(),data.path("targets").get(0).path("criterionId").asString());assertFalse(data.has("company"));assertFalse(data.has("tasks"));assertFalse(data.has("eligibilityRules"));assertFalse(data.path("targets").get(0).has("officialPoints"));server.verify();}
    @Test void scoreOrTaskFieldsAndUnknownResponseFieldsAreRejected(){var text=json.writeValueAsString(response(input()));var root=json.readTree(text);((tools.jackson.databind.node.ObjectNode)root).put("score",90);String extra=json.writeValueAsString(root);assertThrows(AssessmentFailure.class,()->client.parse(extra));root=json.readTree(text);((tools.jackson.databind.node.ObjectNode)root.path("methods").get(0)).put("officialPoints",100);String altered=json.writeValueAsString(root);assertThrows(AssessmentFailure.class,()->client.parse(altered));}
    @Test void recordsWireBeforeOneNetworkExchangeAndSavesMethodsOnly(){
        var in=input();var expected=response(in);String modelContent=json.writeValueAsString(expected);
        String raw=json.writeValueAsString(Map.of("status","completed","model","test-model","output",List.of(Map.of("content",List.of(Map.of("type","output_text","text",modelContent))))));
        var manifest=new ThreeStageAssessmentManifest(client.configuration(),a509.sai42.analysis.llm.AssessmentFixtures.manifest(),PersonnelCountSelector.VERSION);
        var registration=json.createObjectNode().put("analysisId",in.documents().analysisId().toString()).put("inputChecksum",in.checksum()).put("manifestChecksum",manifest.checksum()).put("stage","EXTRACTION");
        var attempt=new LlmLedgerCommands.Attempt(in.documents().requestId(),1);var ledger=mock(LedgerCallAdapter.class);var wire=mock(AssessmentWireStore.class,CALLS_REAL_METHODS);
        when(ledger.storedCall(attempt,registration,AssessmentFailure.Stage.EXTRACTION)).thenReturn(new LedgerCallAdapter.StoredCall(LedgerCallAdapter.StoredState.NOT_STORED,null));
        doAnswer(call->{java.util.function.Function<AssessmentWireStore,LedgerCallAdapter.Validated<NoticeMethodEnrichment.Response>> exchange=call.getArgument(5);
            var validated=exchange.apply(wire);assertFalse(validated.result().has("officialCriteria"));assertEquals(modelContent,validated.modelContent());return validated.value();})
            .when(ledger).executePrepared(eq(attempt),eq(registration),eq("worker"),eq(900),eq(AssessmentFailure.Stage.EXTRACTION),any());
        server.expect(requestTo("https://gms.test/responses")).andExpect(method(HttpMethod.POST)).andExpect(jsonPath("$.max_output_tokens").value(8192)).andRespond(withSuccess(raw,MediaType.APPLICATION_JSON));
        assertEquals(expected,client.recorded(in,manifest,ledger,attempt,registration,"worker",900));
        var order=inOrder(wire);order.verify(wire).beforeSend(eq(attempt.requestId()),anyString(),anyString());order.verify(wire).receivedBytes(eq(attempt.requestId()),eq(200),any());server.verify();
    }
    @Test void validatedStoredMethodResponseIsRecheckedAndNeverResent(){
        var in=input();var expected=response(in);var manifest=new ThreeStageAssessmentManifest(client.configuration(),a509.sai42.analysis.llm.AssessmentFixtures.manifest(),PersonnelCountSelector.VERSION);
        var registration=json.createObjectNode().put("analysisId",in.documents().analysisId().toString()).put("inputChecksum",in.checksum()).put("manifestChecksum",manifest.checksum()).put("stage","EXTRACTION");
        var attempt=new LlmLedgerCommands.Attempt(in.documents().requestId(),1);var ledger=mock(LedgerCallAdapter.class);
        var row=json.createObjectNode();row.set("validated_result_json",json.valueToTree(expected));
        when(ledger.storedCall(attempt,registration,AssessmentFailure.Stage.EXTRACTION)).thenReturn(new LedgerCallAdapter.StoredCall(LedgerCallAdapter.StoredState.VALIDATED,row));
        assertEquals(expected,client.recorded(in,manifest,ledger,attempt,registration,"worker",900));
        verify(ledger,never()).executePrepared(any(),any(),anyString(),anyInt(),any(),any());server.verify();
    }
}
