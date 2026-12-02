package a509.sai42.analysis.llm.application;

import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.*;

/** Runs before inference and before reuse. A version label alone is not execution identity. */
public final class AssessmentExecutionManifestValidator {
    private final AssessmentPromptRegistry prompts;
    private final AssessmentRubricRegistry rubrics;
    public AssessmentExecutionManifestValidator(AssessmentPromptRegistry prompts,AssessmentRubricRegistry rubrics) {
        this.prompts=prompts; this.rubrics=rubrics;
    }
    public void validate(AssessmentExecutionManifest manifest) {
        try {
            if(!rubrics.require(manifest.rubricVersion()).checksum().equals(manifest.rubricChecksum())
                || !new AssessmentExecutionManifest.ExecutionOptions(null,"json_object").equals(manifest.options())
                || !"NONE_V1".equals(manifest.splitPolicy())) throw new IllegalArgumentException();
            validateStage(manifest.classification()); validateStage(manifest.scoring());
            // 정성 비율 채점 구성(11-12): 고정한 프롬프트·루브릭이 등록 내용과 같아야 한다. 공급자·모델은 점수 방식 단계와 같다
            var ratio=manifest.qualitativeRatio();
            if(ratio!=null) {
                if(!QualitativeRatioContract.PROMPT_VERSION.equals(ratio.scoring().promptVersion())
                    || !QualitativeRatioContract.RUBRIC_VERSION.equals(ratio.rubricVersion())
                    || !rubrics.require(ratio.rubricVersion()).checksum().equals(ratio.rubricChecksum())
                    || !ratio.scoring().provider().equals(manifest.scoring().provider())
                    || !ratio.scoring().modelVersion().equals(manifest.scoring().modelVersion())) throw new IllegalArgumentException();
                validateStage(ratio.scoring());
            }
        } catch(RuntimeException ex) {
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Fixed execution configuration is incomplete or differs from registered content");
        }
    }
    public void validateStage(AssessmentExecutionManifest.ProviderStage stage) {
        var prompt=prompts.require(stage.promptVersion());
        if(!prompt.checksum().equals(stage.promptChecksum()) || !prompt.responseSchemaVersion().equals(stage.responseSchemaVersion()))
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Fixed prompt differs from registered content");
    }
}
