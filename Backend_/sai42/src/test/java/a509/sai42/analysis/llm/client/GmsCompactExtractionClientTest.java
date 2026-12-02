package a509.sai42.analysis.llm.client;

import java.net.URI;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.http.*;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.*;
import a509.sai42.analysis.llm.persistence.AssessmentWireStore;
import a509.sai42.common.domain.DataBasis;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class GmsCompactExtractionClientTest {
    final JsonMapper json=new JsonMapper();
    final Clock clock=Clock.fixed(Instant.parse("2026-11-13T00:00:00Z"),ZoneOffset.UTC);
    final RestClient.Builder builder=RestClient.builder();
    final MockRestServiceServer server=MockRestServiceServer.bindTo(builder).build();
    final AssessmentWireStore wire=mock(AssessmentWireStore.class,org.mockito.Mockito.CALLS_REAL_METHODS);
    final AssessmentPromptRegistry prompts=new AssessmentPromptRegistry(new MockEnvironment()
        .withProperty("sai42.analysis.llm.extraction.compact-output-enabled","true"));
    final LlmAssessmentProperties props=new LlmAssessmentProperties(true,"https://gms.test","/chat/completions","secret","model-test",Duration.ofSeconds(5),16000,120000,20,20,"GMS");
    final GmsDocumentExtractionClient client=new GmsDocumentExtractionClient(builder.baseUrl("https://gms.test").build(),props,
        new GmsExtractionProperties(true,"/responses",5,1000,Duration.ofMinutes(2),Set.of("bucket.test")),prompts,wire,clock);
    DocumentExtractionInput input() {
        UUID version=UUID.randomUUID();
        return new DocumentExtractionInput(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),DataBasis.PUBLIC_ONLY,UUID.randomUUID(),version,
            List.of(new AssessmentDocument(UUID.randomUUID(),version,"RFP","a".repeat(64),10,"application/pdf",
                URI.create("https://bucket.test/fixed.pdf?signature=test"),clock.instant().plusSeconds(300))));
    }
    String content(DocumentExtractionInput in) {
        return "{\"r\":\""+in.requestId()+"\",\"h\":\""+in.documentManifestHash()+"\",\"d\":[[0,\"COMPLETE\",null]],\"c\":[[0,1,\"제1조\",\"A 또는 B\"]],\"e\":[[\"e1\",null,\"자격\",\"A OR B\",null,null,null,[0]]],\"o\":[],\"b\":[],\"t\":[],\"x\":[\"문서0 전체\"],\"u\":[]}";
    }
    String envelope(String content,String status) {
        return "{\"id\":\"response-compact\",\"status\":\""+status+"\",\"model\":\"model-test\",\"output\":[{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":"+json.writeValueAsString(content)+"}]}]}";
    }
    @Test void selectionIsOptInAndPinnedInManifest() {
        assertEquals("extraction-v4",new AssessmentPromptRegistry().extraction().name());
        assertEquals("extraction-v5",client.configuration().promptVersion());
        assertEquals("extraction-response-v3-compact",client.configuration().responseSchemaVersion());
        assertEquals(prompts.require("extraction-v5").checksum(),client.configuration().promptChecksum());
    }
    @Test void compactWireIsArchivedUnchangedAndExpandedToExistingIdsAndQuotes() {
        var in=input();String content=content(in),raw=envelope(content,"completed");
        server.expect(requestTo("https://gms.test/responses")).andExpect(method(HttpMethod.POST))
            .andExpect(jsonPath("$.store").value(false)).andExpect(jsonPath("$.max_output_tokens").value(16000))
            .andExpect(jsonPath("$.input[0].content[1].file_url").value(in.documents().getFirst().signedUrl().toString()))
            .andExpect(request->{
                var body=json.readTree(((org.springframework.mock.http.client.MockClientHttpRequest)request).getBodyAsString());
                String text=body.path("input").get(0).path("content").get(0).path("text").asString();
                var manifest=json.readTree(text.substring(text.indexOf('{')));
                assertEquals(json.writeValueAsString(in.documents().stream().map(AssessmentDocument::identity).toList()),json.writeValueAsString(manifest.path("documentManifest")));
                assertFalse(body.toString().contains(in.companyId().toString()));
            }).andRespond(withSuccess(raw,MediaType.APPLICATION_JSON));
        var outcome=client.extract(in);
        assertEquals(content,outcome.content());assertEquals(raw,outcome.providerEnvelope());
        assertEquals("extraction-v5",outcome.promptVersion());
        var c=outcome.response().candidates().getFirst();assertEquals("A OR B",c.detail());
        assertEquals(in.documents().getFirst().documentId(),c.citations().getFirst().documentId());
        assertEquals("A 또는 B",c.citations().getFirst().quote());
        verify(wire).received(in.requestId(),200,raw);server.verify();
    }
    @Test void incompleteOrInvalidCompactOutputIsPreservedAndRejectedWithoutRetry() {
        for(String status:List.of("incomplete","completed")) {
            server.reset();var in=input();String raw=envelope(content(in).substring(0,20),status);
            server.expect(requestTo("https://gms.test/responses")).andRespond(withSuccess(raw,MediaType.APPLICATION_JSON));
            var failure=assertThrows(AssessmentFailure.class,()->client.extract(in));
            assertEquals(status.equals("incomplete")?AssessmentFailure.Kind.TRUNCATED:AssessmentFailure.Kind.MALFORMED,failure.kind());
            verify(wire).received(in.requestId(),200,raw);server.verify();
        }
    }
}
