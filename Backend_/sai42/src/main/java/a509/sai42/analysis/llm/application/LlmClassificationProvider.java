package a509.sai42.analysis.llm.application;
import java.util.Objects;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.ChatCompletionGateway.*;
/** Replacement point B, current implementation: BE3 calls the LLM itself through the chat gateway. */
public final class LlmClassificationProvider implements ClassificationProvider {
    private final ChatCompletionGateway gateway; private final ClassificationPromptFactory prompts;
    private final ClassificationResponseParser parser; private final LlmProviderSettings settings;
    public LlmClassificationProvider(ChatCompletionGateway gateway,ClassificationPromptFactory prompts,ClassificationResponseParser parser,LlmProviderSettings settings) {
        this.gateway=Objects.requireNonNull(gateway); this.prompts=Objects.requireNonNull(prompts); this.parser=Objects.requireNonNull(parser); this.settings=Objects.requireNonNull(settings);
    }
    @Override public void validateConfiguration(AssessmentExecutionManifest.ProviderStage stage,AssessmentExecutionManifest.Budget budget) {
        settings.validate(stage,budget);
    }
    @Override public ClassificationOutcome classify(ClassificationInput input) {
        var prepared=prepare(input);
        return outcome(prepared,gateway.complete(prepared.request()));
    }
    @Override public RecordedChatCalls.Prepared prepare(ClassificationInput input) {
        var prompt=prompts.create(input);
        var request=new ChatRequest(AssessmentFailure.Stage.CLASSIFICATION,input.classificationRequestId(),settings.model(),prompt.systemPrompt(),prompt.userPrompt(),
            prompt.responseSchemaVersion(),settings.maxOutputTokens());
        if(request.promptChars()>settings.maxRequestChars())
            throw new AssessmentFailure(AssessmentFailure.Stage.CLASSIFICATION,AssessmentFailure.Kind.BUDGET,"Classification prompt exceeds the character budget");
        return new RecordedChatCalls.Prepared(request,prompt.promptVersion());
    }
    @Override public ClassificationOutcome outcome(RecordedChatCalls.Prepared prepared,Completion completion) {
        return new ClassificationOutcome(parser.parse(completion.text()),completion.text(),completion.requestSha256(),completion.modelVersion(),prepared.promptVersion(),completion.wire());
    }
}
