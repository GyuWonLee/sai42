package a509.sai42.analysis.llm.application;

import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class IndexedClassificationInputTest {
    @Test void repeatedReferencesAreLosslessAndDoNotRepeatFullIdentityPerRule(){
        var seed=seed();var evidence=new ArrayList<>(seed.allowedEvidence());
        for(int i=0;i<30;i++)evidence.add(notice("source-"+i,"단위·예외·숫자 10.50 원문 "+i));
        var refs=evidence.stream().filter(e->e.ref().domain()==EvidenceDomain.NOTICE).map(AllowedEvidence::ref).toList();
        var rules=new ArrayList<ClassificationInput.EligibilityRule>();for(int i=0;i<20;i++)rules.add(new ClassificationInput.EligibilityRule(UUID.randomUUID(),null,"CONDITION","OR",true,"조건 A 또는 B, 단서 보존 "+i,"PARTICIPATING_COMPANY",refs));
        var input=new ClassificationInput(seed.classificationRequestId(),seed.analysisId(),seed.inputHash(),seed.companyId(),seed.dataBasis(),seed.applicationContext(),seed.fixedVersions(),seed.criteriaCatalogVersion(),seed.classificationPolicyVersion(),"classification-v5",seed.criteriaCatalog(),rules,seed.officialCriteria(),seed.tasks(),seed.company(),evidence,seed.evidenceSelection(),seed.inputCoverage());
        var encoded=IndexedClassificationInput.encode(input);var restored=IndexedClassificationInput.decode(encoded);
        assertEquals(input,restored);assertEquals(CanonicalHashing.sha256(input),CanonicalHashing.sha256(restored));
        assertTrue(CanonicalHashing.canonicalJson(encoded).length()<CanonicalHashing.canonicalJson(input).length()/2);
        assertEquals("OR",restored.eligibilityRules().getFirst().logicalOperator());assertEquals(evidence,restored.allowedEvidence());
    }
    @Test void invalidEvidenceIndexAndChangedHashAreRejected(){var encoded=IndexedClassificationInput.encode(seed());
        ((tools.jackson.databind.node.ObjectNode)encoded.path("eligibilityRules").get(0)).set("noticeEvidence",new JsonMapper().createArrayNode().add(999));
        assertThrows(IllegalArgumentException.class,()->IndexedClassificationInput.decode(encoded));
        var altered=IndexedClassificationInput.encode(seed());((tools.jackson.databind.node.ArrayNode)altered.path("allowedEvidence").get(0)).set(3,new JsonMapper().getNodeFactory().stringNode("0".repeat(64)));
        assertThrows(RuntimeException.class,()->IndexedClassificationInput.decode(altered));
    }
    @Test void selectedEvidenceDoesNotPromoteOmittedFactReferences(){var input=seed();
        var selected=input.allowedEvidence().stream().filter(e->e.ref().domain()==EvidenceDomain.NOTICE).toList();
        var filtered=input.withEvidence(selected,input.evidenceSelection(),input.inputCoverage());
        assertEquals(filtered,IndexedClassificationInput.decode(IndexedClassificationInput.encode(filtered)));
        assertEquals(selected,IndexedClassificationInput.decode(IndexedClassificationInput.encode(filtered)).allowedEvidence());
    }
    @Test void legacyPromptStillReceivesTheOriginalDomainShape(){var factory=new ClassificationPromptFactory(new a509.sai42.analysis.llm.config.AssessmentPromptRegistry());var input=seed();
        assertEquals("### DATA\n"+CanonicalHashing.canonicalJson(input),factory.create(input).userPrompt());}
    @Test void adoptedHierarchyQueryBudgetIsFixedWithoutChangingLegacyOrRequestCap(){
        var extraction=org.mockito.Mockito.mock(DocumentExtractionProvider.class);
        var methods=org.mockito.Mockito.mock(a509.sai42.analysis.llm.client.GmsNoticeMethodClient.class);
        var prompts=new a509.sai42.analysis.llm.config.AssessmentPromptRegistry();
        var template=prompts.require(NoticeMethodEnrichment.PROMPT);
        var stage=new AssessmentExecutionManifest.ProviderStage("GMS","test-model",template.name(),template.checksum(),template.responseSchemaVersion());
        org.mockito.Mockito.when(extraction.configuration()).thenReturn(stage);
        org.mockito.Mockito.when(methods.configuration()).thenReturn(stage);
        var settings=new a509.sai42.analysis.llm.config.LlmAssessmentProperties(false,null,null,null,"test-model",null,0,0,0,0,null);
        var rubrics=new a509.sai42.analysis.llm.config.AssessmentRubricRegistry(new org.springframework.core.env.StandardEnvironment());
        var legacy=new a509.sai42.analysis.llm.config.ThreeStageManifestFactory(extraction,prompts,settings,rubrics).create("catalog","policy","assessment-rubric-v1");
        var adopted=new a509.sai42.analysis.llm.config.ThreeStageManifestFactory(extraction,prompts,settings,rubrics,methods).create("catalog","policy","assessment-rubric-v1");
        assertEquals(20,legacy.assessment().budget().maxQueries());assertEquals(64,adopted.assessment().budget().maxQueries());
        assertEquals(120000,adopted.assessment().budget().maxRequestChars());assertEquals("classification-v5",adopted.assessment().classification().promptVersion());
    }
    /** 원문 추출 모드(11-17)는 classification-v6, BE2 채택 모드는 그대로 v5. v6도 색인 전송을 쓴다. */
    @Test void sourceExtractionModeUsesClassificationV6WithIndexedTransport(){
        var extraction=org.mockito.Mockito.mock(DocumentExtractionProvider.class);
        var prompts=new a509.sai42.analysis.llm.config.AssessmentPromptRegistry();
        var notice=prompts.require(a509.sai42.analysis.notice.GmsNoticeExtractionClient.PROMPT);
        var noticeStage=new AssessmentExecutionManifest.ProviderStage("GMS","test-model",notice.name(),notice.checksum(),notice.responseSchemaVersion());
        var settings=new a509.sai42.analysis.llm.config.LlmAssessmentProperties(false,null,null,null,"test-model",null,0,0,0,0,null);
        var rubrics=new a509.sai42.analysis.llm.config.AssessmentRubricRegistry(new org.springframework.core.env.StandardEnvironment());
        var source=new a509.sai42.analysis.llm.config.ThreeStageManifestFactory(extraction,prompts,settings,rubrics,null,noticeStage).create("catalog","policy","assessment-rubric-v1");
        assertEquals("classification-v6",source.assessment().classification().promptVersion());
        assertEquals("classification-response-v1",source.assessment().classification().responseSchemaVersion());
        assertEquals(64,source.assessment().budget().maxQueries());
        var v6=prompts.require("classification-v6").text();
        assertTrue(v6.contains("Relatedness is enough here"));assertTrue(v6.contains("is not a missing\n      input"));
        var seed=seed();
        var input=new ClassificationInput(seed.classificationRequestId(),seed.analysisId(),seed.inputHash(),seed.companyId(),seed.dataBasis(),seed.applicationContext(),seed.fixedVersions(),seed.criteriaCatalogVersion(),seed.classificationPolicyVersion(),"classification-v6",seed.criteriaCatalog(),seed.eligibilityRules(),seed.officialCriteria(),seed.tasks(),seed.company(),seed.allowedEvidence(),seed.evidenceSelection(),seed.inputCoverage());
        var prompt=new ClassificationPromptFactory(prompts).create(input);
        assertEquals("classification-v6",prompt.promptVersion());
        assertTrue(prompt.userPrompt().contains("classification-input-indexed-v1"));
    }
}
