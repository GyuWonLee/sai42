package a509.sai42.analysis.llm.config;

import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import a509.sai42.analysis.input.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.application.*;
import a509.sai42.analysis.llm.persistence.*;
import a509.sai42.integration.storage.FileStorage;

/** Opt-in wiring. Missing BE2 approval/reference or durable stores intentionally prevents activation. */
@Configuration
@ConditionalOnProperty(name="sai42.analysis.llm.three-stage.enabled",havingValue="true")
public class ThreeStageAssessmentConfiguration {
    @Bean
    @ConditionalOnProperty(name="sai42.analysis.llm.pipeline.enabled",havingValue="true")
    a509.sai42.analysis.worker.LlmAnalysisExecutionPipeline llmAnalysisExecutionPipeline(
        a509.sai42.analysis.worker.LlmAnalysisExecutionPipeline.Bindings bindings,ThreeStageAssessmentService assessment,
        org.springframework.beans.factory.ObjectProvider<a509.sai42.analysis.taskfit.TaskFitAssessmentStage> taskFit,
        org.springframework.beans.factory.ObjectProvider<a509.sai42.analysis.worker.AdoptedNoticeAssessment> adopted) {
        // Without a TaskMatchClient (API 9.6) there is no task-fit stage; 101 then cannot reach SUCCEEDED, which is intended.
        return new a509.sai42.analysis.worker.LlmAnalysisExecutionPipeline(bindings,assessment,taskFit.getIfAvailable(),adopted.getIfAvailable());
    }
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnBean(a509.sai42.analysis.taskfit.integration.TaskMatchClient.class)
    a509.sai42.analysis.taskfit.TaskFitAssessmentStage taskFitAssessmentStage(a509.sai42.analysis.taskfit.integration.TaskMatchClient client) {
        return new a509.sai42.analysis.taskfit.TaskFitAssessmentStage(client);
    }
    @Bean
    ThreeStageManifestFactory threeStageManifestFactory(DocumentExtractionProvider extraction,AssessmentPromptRegistry prompts,LlmAssessmentProperties llm,AssessmentRubricRegistry rubrics,
            org.springframework.beans.factory.ObjectProvider<a509.sai42.analysis.llm.client.GmsNoticeMethodClient> methods,
            org.springframework.beans.factory.ObjectProvider<a509.sai42.analysis.notice.GmsNoticeExtractionClient> noticeExtraction,
            @org.springframework.beans.factory.annotation.Value("${sai42.analysis.llm.use-parsed-data:true}") boolean useParsedData) {
        // 원문 추출 모드(11-17): 스위치가 false면 공고 단위 1단계 구성을 실행 구성에 고정한다. 공고 추출 클라이언트가 없으면(1단계 PDF 호출 꺼짐)
        // 지금 구성 그대로다(입력 고정에서 보류된다)
        var notice=useParsedData?null:noticeExtraction.getIfAvailable();
        return new ThreeStageManifestFactory(extraction,prompts,llm,rubrics,methods.getIfAvailable(),notice==null?null:notice.configuration());
    }
    @Bean
    StoredNoticeAssessmentDocumentSource assessmentDocuments(StoredNoticeAssessmentDocumentSource.References references,
        FileStorage storage,LlmAssessmentProperties llm,GmsExtractionProperties extraction) {
        if(!llm.enabled() || !extraction.enabled()) throw new IllegalStateException("Three-stage assessment requires both LLM and extraction enable flags");
        Duration ttl=llm.timeout().plus(extraction.minimumUrlValidity()).plusSeconds(60);
        return new StoredNoticeAssessmentDocumentSource(references,storage,Clock.systemUTC(),ttl,extraction.maxFiles(),extraction.maxTotalBytes());
    }
    @Bean
    ThreeStageAssessmentService threeStageAssessmentService(CompanyAnalysisInputAssembler company,
        StoredNoticeAssessmentDocumentSource documents,DocumentExtractionProvider extraction,DocumentExtractionRepository repository,
        AssessmentArtifactStore artifacts,NoticeExtractionApproval approval,ChatCompletionGateway gateway,
        AssessmentPromptRegistry prompts,AssessmentRubricRegistry rubrics,LlmAssessmentProperties llm,
        ScoringPlanRepository scoringPlans,AssessmentExecutionRepository executionRecords) {
        var settings=new LlmProviderSettings(llm.provider(),llm.model(),llm.maxOutputTokens(),llm.maxRequestChars());
        var assessment=new LlmAssessmentService(new RuleBasedEvidenceSelector(),
            new LlmClassificationProvider(gateway,new ClassificationPromptFactory(prompts),new ClassificationResponseParser(),settings),
            new ClassificationResponseValidator(),new ScoringPlanFactory(rubrics),new ScoringPlanValidator(),
            new LlmScoringProvider(gateway,new AssessmentPromptFactory(prompts,rubrics,AssessmentPromptRegistry.THREE_STAGE_SCORING),new AssessmentResponseParser(),settings),
            new QualitativeRatioScoringProvider(gateway,prompts,settings),
            new AssessmentResponseValidator(),rubrics,scoringPlans,executionRecords,artifacts,Clock.systemUTC());
        return new ThreeStageAssessmentService(company,documents,extraction,new DocumentExtractionResponseValidator(),repository,artifacts,approval,assessment);
    }
}
