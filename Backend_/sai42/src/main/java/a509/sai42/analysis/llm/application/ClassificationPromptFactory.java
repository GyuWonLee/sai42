package a509.sai42.analysis.llm.application;
import java.util.Objects;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.AssessmentPromptRegistry;
/** Stage-1 prompt: versioned instructions plus the canonical JSON of the common input. Nothing else is added. */
public final class ClassificationPromptFactory {
    public record Prompt(String systemPrompt,String userPrompt,String promptVersion,String promptChecksum,String responseSchemaVersion) {}
    private final AssessmentPromptRegistry prompts;
    public ClassificationPromptFactory(AssessmentPromptRegistry prompts) { this.prompts=Objects.requireNonNull(prompts); }
    public Prompt create(ClassificationInput input) {
        var template=prompts.require(input.promptVersion());
        if(template.responseSchemaVersion()==null || !template.name().startsWith("classification-"))
            throw new AssessmentFailure(AssessmentFailure.Stage.CLASSIFICATION,AssessmentFailure.Kind.VALIDATION,"Prompt version is not a classification prompt");
        Object wire=("classification-v5".equals(input.promptVersion())||"classification-v6".equals(input.promptVersion()))?IndexedClassificationInput.encode(input):input;
        return new Prompt(template.text(),"### DATA\n"+CanonicalHashing.canonicalJson(wire),template.name(),template.checksum(),template.responseSchemaVersion());
    }
}
