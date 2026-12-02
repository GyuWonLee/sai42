package a509.sai42.analysis.llm.application;

import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.AssessmentPromptRegistry;
import static org.junit.jupiter.api.Assertions.*;

class ScopedExtractionContractTest {
    String body() {
        return """
            {"schemaVersion":"extraction-response-v4-scoped","requestId":"00000000-0000-0000-0000-000000000002",
             "documentManifestHash":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
             "documentReadStatus":[{"documentId":"00000000-0000-0000-0000-000000000001","status":"COMPLETE","reason":null}],
             "eligibilityCandidates":[],"officialCriteria":[],"officialBonusCriteria":[],"taskCandidates":[],
             "extractionCoverage":[],"unresolvedItems":[],"reviewItems":[],"processingNotes":[
               {"code":"NO_BONUS_FOUND","detail":"별도 가산 없음","noticeCitations":[
                 {"documentId":"00000000-0000-0000-0000-000000000001","page":9,"location":"평가표","quote":"기술 90 가격 10"}]}]}
            """;
    }
    @Test void scopedContractIsExplicitOptInAndOldPromptsRemainDefault() {
        var legacy=new AssessmentPromptRegistry();assertEquals("extraction-v4",legacy.extraction().name());
        var compact=new AssessmentPromptRegistry(new MockEnvironment().withProperty("sai42.analysis.llm.extraction.compact-output-enabled","true"));
        assertEquals("extraction-v5",compact.extraction().name());
        var scoped=new AssessmentPromptRegistry(new MockEnvironment().withProperty("sai42.analysis.llm.extraction.scoped-review-enabled","true"));
        assertEquals(ExtractionReview.SCHEMA,scoped.extraction().responseSchemaVersion());
        assertTrue(scoped.extraction().text().contains("never decide which document wins"));
    }
    @Test void processingNotesSurviveParsingAndLedgerSerializationButDoNotProveNormalEmpty() {
        var parsed=new DocumentExtractionResponseParser().parseScoped(body());
        assertEquals(1,parsed.review().processingNotes().size());
        var mapper=new JsonMapper();assertEquals(parsed,mapper.readValue(mapper.writeValueAsString(parsed),DocumentExtractionResponse.class));
        assertFalse(new ExtractionReviewPolicy().assess(parsed).allows(ExtractionReview.Scope.TASK_FIT));
    }
    @Test void oldParserCannotSilentlyDiscardNewReviewFields() {
        assertThrows(AssessmentFailure.class,()->new DocumentExtractionResponseParser().parse(body()));
        assertThrows(AssessmentFailure.class,()->new DocumentExtractionResponseParser().parseScoped(body().replace("extraction-response-v4-scoped","extraction-response-v2")));
        assertThrows(AssessmentFailure.class,()->new DocumentExtractionResponseParser().parseScoped(body().replace("NO_BONUS_FOUND","INFO")));
        assertThrows(AssessmentFailure.class,()->new DocumentExtractionResponseParser().parseScoped(body().replace("\"reviewItems\":[],","")));
    }
    @Test void scopedManifestPinsTheClassifierThatPreservesServerSourceReviewJudgments() {
        var prompts=new AssessmentPromptRegistry(new MockEnvironment().withProperty("sai42.analysis.llm.extraction.scoped-review-enabled","true"));
        var p=prompts.extraction();var provider=org.mockito.Mockito.mock(DocumentExtractionProvider.class);
        org.mockito.Mockito.when(provider.configuration()).thenReturn(new AssessmentExecutionManifest.ProviderStage("GMS","model-test",p.name(),p.checksum(),p.responseSchemaVersion()));
        var properties=new a509.sai42.analysis.llm.config.LlmAssessmentProperties(true,"https://gms.test","/chat","test-only","model-test",java.time.Duration.ofSeconds(5),8192,120000,20,20,"GMS");
        var manifest=new a509.sai42.analysis.llm.config.ThreeStageManifestFactory(provider,prompts,properties).create("criteria-catalog-v1","classification-policy-v1","assessment-rubric-v1");
        assertEquals("extraction-v6",manifest.extraction().promptVersion());assertEquals("classification-v5",manifest.assessment().classification().promptVersion());
        assertTrue(prompts.require("classification-v5").text().contains("Preserve those statuses exactly"));
        org.mockito.Mockito.verify(provider,org.mockito.Mockito.never()).extract(org.mockito.ArgumentMatchers.any());
    }
}
