package a509.sai42.analysis.llm.config;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import static org.junit.jupiter.api.Assertions.*;
class AssessmentRegistriesTest {
    @Test void promptsLoadWithGoldenChecksumsAndRejectEdits() throws Exception {
        var registry=new AssessmentPromptRegistry();
        var classification=registry.require("classification-v1");
        assertEquals("6715fda5019aaf5168a9bff5e3d0298f34347a8ae91a42811819c311058d270a",classification.checksum());
        assertEquals("classification-response-v1",classification.responseSchemaVersion()); assertTrue(classification.text().contains("stage 1 only"));
        assertEquals("1d9cfc189c2a8b5be945ad45662adbdcd798517108565b67cbca6d248d4c58f7",registry.require("scoring-v1").checksum());
        assertThrows(IllegalArgumentException.class,()->registry.require("scoring-v9"));
        byte[] bytes=new ClassPathResource("analysis-prompts/scoring-v1.md").getContentAsByteArray(); bytes[0]^=1;
        assertThrows(IllegalStateException.class,()->AssessmentPromptRegistry.decode("scoring-v1",registry.require("scoring-v1").checksum(),bytes));
    }
    @Test void rubricV1ApprovesNoBonusAndMarksPriceLikeMethodsNotEvaluable() throws Exception {
        var registry=new AssessmentRubricRegistry(new MockEnvironment()); var rubric=registry.active();
        assertEquals("assessment-rubric-v1",rubric.version()); assertEquals("5605b823fa78fc71a00624041e00e141d256d646542b94d0035d5ff68cfdae7d",rubric.checksum());
        assertFalse(rubric.includeEligibilityContext());
        assertEquals("official-qualitative-v1",rubric.officialRubric("QUALITATIVE").orElseThrow().rubricId()); assertTrue(rubric.officialRubric("UNKNOWN").isEmpty());
        assertTrue(rubric.requiresAbsentInput("PRICE")); assertFalse(rubric.requiresAbsentInput("QUALITATIVE"));
        assertTrue(rubric.approvedBonus("PURPOSE_TASK_FIT").isEmpty()); assertTrue(rubric.approvedBonus("NOT_LISTED").isEmpty());
        assertThrows(IllegalArgumentException.class,()->registry.require("assessment-rubric-v0"));
        assertThrows(IllegalArgumentException.class,()->new AssessmentRubricRegistry(new MockEnvironment().withProperty("be3.analysis.rubric-version","missing")));
        byte[] bytes=new ClassPathResource("analysis-rubrics/assessment-rubric-v1.json").getContentAsByteArray(); bytes[0]^=1;
        assertThrows(IllegalStateException.class,()->AssessmentRubricRegistry.decode("assessment-rubric-v1",rubric.checksum(),bytes));
    }
    @Test void threeStagePromptsPreservePersonnelAndVerificationInstructionsWithoutEditingV1() {
        var registry=new AssessmentPromptRegistry();
        for(String name:java.util.List.of("extraction-v1","classification-v2","scoring-v2")) {
            var prompt=registry.require(name);assertNotNull(prompt.checksum());assertTrue(prompt.text().contains("personnelAssessment"));
        }
        assertNotEquals(registry.require("scoring-v1").checksum(),registry.require("scoring-v2").checksum());
    }
    @Test void activeThreeStageManifestPinsNewPromptsAndInvalidatesPreviousConfiguration() {
        var prompts=new AssessmentPromptRegistry();
        var extraction=org.mockito.Mockito.mock(a509.sai42.analysis.llm.api.DocumentExtractionProvider.class);
        var prompt=prompts.require(AssessmentPromptRegistry.THREE_STAGE_EXTRACTION);
        var stage=new a509.sai42.analysis.llm.api.AssessmentExecutionManifest.ProviderStage(
            "GMS","fixed-model",prompt.name(),prompt.checksum(),prompt.responseSchemaVersion());
        org.mockito.Mockito.when(extraction.configuration()).thenReturn(stage);
        var properties=new LlmAssessmentProperties(false,null,null,null,"fixed-model",null,4096,120000,20,20,"GMS");
        var manifest=new ThreeStageManifestFactory(extraction,prompts,properties).create("catalog-v1","policy-v1","assessment-rubric-v1");
        assertEquals("extraction-v4",manifest.extraction().promptVersion());
        assertEquals("extraction-response-v2",manifest.extraction().responseSchemaVersion());
        assertEquals("classification-v4",manifest.assessment().classification().promptVersion());
        assertEquals("scoring-v6",manifest.assessment().scoring().promptVersion());
        assertEquals("classification-response-v1",manifest.assessment().classification().responseSchemaVersion());
        assertEquals("scoring-response-v2",manifest.assessment().scoring().responseSchemaVersion());
        assertNotEquals(prompts.require("classification-v2").checksum(),manifest.assessment().classification().promptChecksum());
        assertNotEquals(prompts.require("scoring-v2").checksum(),manifest.assessment().scoring().promptChecksum());
        assertEquals("baa3348a287eed6c8d431ed42a699ed8c6f9f1bc01729b83c53d736bb1445f2e",prompt.checksum());
        assertEquals("5dba5d0b9c7f41a83ffa50444e8585e0878521e00276b222f7d8c6bea782a842",prompts.require("extraction-v3").checksum());
        assertEquals("aa392767f21426ced55ce8f6dacfc9cfb271b687ee92cab6ace672cc20820dfe",manifest.assessment().classification().promptChecksum());
        assertEquals("ac212491689aa3f3c82b0250459ea225b3f4a824658b3da0fea981fc6aeb0261",manifest.assessment().scoring().promptChecksum());
        assertEquals("dc9f92cb8fe4ba5a026a9fe88bb71da7cddfd4da482590295f4df4d362632e01",prompts.require("scoring-v5").checksum());
        assertEquals("15b345ed64a94b0faf99b581984c23bcbc903c7af9694e64b5d1fcaaf71645a3",prompts.require("scoring-v4").checksum());
    }

    @Test void employeeV6PromptsPinTrustAndWorkplaceScopeWithoutChangingHistoricalTemplates() {
        var registry=new AssessmentPromptRegistry();
        for(String name:java.util.List.of("extraction-v3","classification-v4","scoring-v4")) {
            var text=registry.require(name).text().replaceAll("\\s+"," ");
            assertTrue(text.contains("SELF_REPORTED"));assertTrue(text.contains("NPS_SUBSCRIBER"));
            assertTrue(text.contains("G2B_REGISTERED"));assertTrue(text.contains("verificationStatus"));
            assertTrue(text.contains("one approved workplace"));assertTrue(text.contains("UNVERIFIED"));
        }
        assertEquals("05f379075f7855e0a539dd42d464fe21113972356c4eaab3b716f2b81645617d",registry.require("extraction-v2").checksum());
        assertEquals("8a82966d3e09e34ad96f251e00a6f041230ee7d059241b8db80d0e8f14bf6067",registry.require("classification-v3").checksum());
        assertEquals("876813577cf027315c42456ec27ab75aba405c87ced972ac334b5989ccc929b2",registry.require("scoring-v3").checksum());
    }
    @Test void stageOneExtractionPromptAttachesNoticeFilesOnlyAndReturnsTheContractShape() {
        var text=new AssessmentPromptRegistry().require("extraction-v4").text();
        assertFalse(text.contains("companyJson"));assertTrue(text.replaceAll("\\s+"," ").contains("No company data is attached here"));
        for(String key:java.util.List.of("documentReadStatus","eligibilityCandidates","officialCriteria","officialBonusCriteria","taskCandidates",
            "originalPoints","noticeCitations","extractionCoverage","unresolvedItems","evaluationType")) assertTrue(text.contains(key),key);
    }
}
