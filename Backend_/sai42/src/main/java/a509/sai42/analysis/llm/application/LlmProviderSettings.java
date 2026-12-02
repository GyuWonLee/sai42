package a509.sai42.analysis.llm.application;
import a509.sai42.analysis.llm.config.LlmAssessmentProperties;
import a509.sai42.analysis.llm.api.*;
/** Provider-neutral call settings fixed per execution; keeps application classes free of Spring configuration. */
public record LlmProviderSettings(String provider,String model,int maxOutputTokens,int maxRequestChars) {
    public LlmProviderSettings {
        if(provider==null || provider.isBlank() || model==null || model.isBlank()) throw new IllegalArgumentException("provider/model required");
        if(maxOutputTokens<=0 || maxRequestChars<=0) throw new IllegalArgumentException("positive limits required");
    }
    public static LlmProviderSettings of(LlmAssessmentProperties properties) {
        return new LlmProviderSettings(properties.provider(),properties.model(),properties.maxOutputTokens(),properties.maxRequestChars());
    }
    public void validate(AssessmentExecutionManifest.ProviderStage stage,AssessmentExecutionManifest.Budget budget) {
        if(!provider.equals(stage.provider()) || !model.equals(stage.modelVersion()) || maxOutputTokens!=budget.maxOutputTokens()
            || maxRequestChars!=budget.maxRequestChars())
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Provider settings differ from fixed configuration");
    }
}
