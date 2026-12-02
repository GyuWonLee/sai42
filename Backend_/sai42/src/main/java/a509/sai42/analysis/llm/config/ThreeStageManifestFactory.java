package a509.sai42.analysis.llm.config;

import a509.sai42.analysis.input.PersonnelCountSelector;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.application.QualitativeRatioContract;
import a509.sai42.analysis.llm.application.RuleBasedEvidenceSelector;

/** Fix this configuration before inference; never switch model/prompt halfway through a request. */
public final class ThreeStageManifestFactory {
    private final DocumentExtractionProvider extraction;private final AssessmentPromptRegistry prompts;private final LlmAssessmentProperties llm;
    private final AssessmentRubricRegistry rubrics;
    private final a509.sai42.analysis.llm.client.GmsNoticeMethodClient methods;
    public ThreeStageManifestFactory(DocumentExtractionProvider extraction,AssessmentPromptRegistry prompts,LlmAssessmentProperties llm) {
        this(extraction,prompts,llm,new AssessmentRubricRegistry(new org.springframework.core.env.StandardEnvironment()));
    }
    public ThreeStageManifestFactory(DocumentExtractionProvider extraction,AssessmentPromptRegistry prompts,LlmAssessmentProperties llm,AssessmentRubricRegistry rubrics) {
        this(extraction,prompts,llm,rubrics,null);
    }
    public ThreeStageManifestFactory(DocumentExtractionProvider extraction,AssessmentPromptRegistry prompts,LlmAssessmentProperties llm,AssessmentRubricRegistry rubrics,
            a509.sai42.analysis.llm.client.GmsNoticeMethodClient methods) {
        this(extraction,prompts,llm,rubrics,methods,null);
    }
    /**
     * @param noticeExtraction 원문 추출 모드(11-17)의 공고 단위 1단계 구성. null이 아니면 1단계 자리에 이 구성을 고정하고(분석별 1단계 호출 없음)
     *                         분류는 classification-v6을 쓴다(채택 경로는 v5). 스위치가 true(BE2 채택)이면 null로 넘긴다
     */
    public ThreeStageManifestFactory(DocumentExtractionProvider extraction,AssessmentPromptRegistry prompts,LlmAssessmentProperties llm,AssessmentRubricRegistry rubrics,
            a509.sai42.analysis.llm.client.GmsNoticeMethodClient methods,AssessmentExecutionManifest.ProviderStage noticeExtraction) {
        this.extraction=extraction;this.prompts=prompts;this.llm=llm;
        this.rubrics=rubrics;
        this.methods=methods;
        this.noticeExtraction=noticeExtraction;
    }
    private final AssessmentExecutionManifest.ProviderStage noticeExtraction;
    public ThreeStageAssessmentManifest create(String catalogVersion,String policyVersion,String rubricVersion) {
        boolean source=noticeExtraction!=null;
        boolean adopted=methods!=null||source;
        boolean scoped=!adopted&&ExtractionReview.SCHEMA.equals(extraction.configuration().responseSchemaVersion());
        var downstream=new AssessmentExecutionManifest(new AssessmentExecutionManifest.EvidenceSelection(AssessmentExecutionManifest.SelectionMethod.RULES,RuleBasedEvidenceSelector.VERSION,null),
            stage(source?AssessmentPromptRegistry.SOURCE_EXTRACTION_CLASSIFICATION:!adopted&&!scoped?AssessmentPromptRegistry.THREE_STAGE_CLASSIFICATION:"classification-v5"),stage(AssessmentPromptRegistry.THREE_STAGE_SCORING),catalogVersion,policyVersion,rubricVersion,
            // Adopted hierarchy retains parent criteria as well as leaves. These are local lexical
            // queries in one classification request, not additional provider transmissions.
            new AssessmentExecutionManifest.Budget(llm.maxRequestChars(),!adopted?llm.maxQueries():Math.max(64,llm.maxQueries()),llm.maxCandidatesPerQuery(),llm.maxOutputTokens()),"NONE_V1")
            .withConfiguration(rubrics.require(rubricVersion).checksum(),new AssessmentExecutionManifest.ExecutionOptions(null,"json_object"))
            // 정성 비율 채점(11-12): 분기는 추출 뒤 정해지므로 쓸 수 있는 프롬프트·루브릭을 고정 때 함께 정한다
            .withQualitativeRatio(new AssessmentExecutionManifest.QualitativeRatio(stage(QualitativeRatioContract.PROMPT_VERSION),
                QualitativeRatioContract.RUBRIC_VERSION,rubrics.require(QualitativeRatioContract.RUBRIC_VERSION).checksum()));
        return new ThreeStageAssessmentManifest(source?noticeExtraction:methods==null?extraction.configuration():methods.configuration(),downstream,PersonnelCountSelector.VERSION);
    }
    private AssessmentExecutionManifest.ProviderStage stage(String name) {
        var p=prompts.require(name);return new AssessmentExecutionManifest.ProviderStage(llm.provider(),llm.model(),p.name(),p.checksum(),p.responseSchemaVersion());
    }
}
