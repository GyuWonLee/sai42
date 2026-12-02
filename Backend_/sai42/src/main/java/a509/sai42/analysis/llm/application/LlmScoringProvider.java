package a509.sai42.analysis.llm.application;
import java.util.Objects;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.ChatCompletionGateway.*;
/** Second-stage provider: fixed plan in, parsed scoring response out, through the same chat gateway. */
public final class LlmScoringProvider implements ScoringProvider {
    private final ChatCompletionGateway gateway; private final AssessmentPromptFactory prompts; private final AssessmentResponseParser parser; private final LlmProviderSettings settings;
    public LlmScoringProvider(ChatCompletionGateway gateway,AssessmentPromptFactory prompts,AssessmentResponseParser parser,LlmProviderSettings settings) {
        this.gateway=Objects.requireNonNull(gateway); this.prompts=Objects.requireNonNull(prompts); this.parser=Objects.requireNonNull(parser); this.settings=Objects.requireNonNull(settings);
    }
    @Override public void validateConfiguration(AssessmentExecutionManifest.ProviderStage stage,AssessmentExecutionManifest.Budget budget) {
        settings.validate(stage,budget);
        if(!prompts.promptVersion().equals(stage.promptVersion())) throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Scoring prompt differs from fixed configuration");
    }
    @Override public ScoringOutcome score(ScoringRequest request) {
        var prepared=prepare(request);
        return outcome(prepared,gateway.complete(prepared.request()));
    }
    @Override public RecordedChatCalls.Prepared prepare(ScoringRequest request) {
        var prompt=prompts.create(request);
        var chat=new ChatRequest(AssessmentFailure.Stage.SCORING,request.scoringRequestId(),settings.model(),prompt.systemPrompt(),prompt.userPrompt(),prompt.responseSchemaVersion(),settings.maxOutputTokens());
        if(chat.promptChars()>settings.maxRequestChars()) throw new AssessmentFailure(AssessmentFailure.Stage.SCORING,AssessmentFailure.Kind.BUDGET,"Scoring prompt exceeds the character budget");
        return new RecordedChatCalls.Prepared(chat,prompt.promptVersion());
    }
    @Override public ScoringOutcome outcome(RecordedChatCalls.Prepared prepared,Completion completion) {
        return new ScoringOutcome(parser.parse(completion.text()),completion.text(),completion.requestSha256(),completion.modelVersion(),prepared.promptVersion(),completion.wire());
    }
}
