package a509.sai42.analysis.llm.application;
import java.util.Objects;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.AssessmentPromptRegistry;
import static a509.sai42.analysis.llm.api.ChatCompletionGateway.*;
/**
 * 정성 비율 채점 공급자(scoring-qualitative-ratio-v1, 11-12). 기존 점수 방식 공급자와 같은 채팅 게이트웨이·원장 경로를 쓰고,
 * 프롬프트·요청 DATA·응답 해석만 비율 계약({@link QualitativeRatioContract})을 따른다.
 * 응답 검증은 원장에 보관된 요청 본문의 DATA와 대조한다(보낸 그대로가 기준). 전송 실패·잘림은 게이트웨이·원장 정책이 다룬다.
 */
public final class QualitativeRatioScoringProvider implements ScoringProvider {
    private final ChatCompletionGateway gateway; private final AssessmentPromptRegistry prompts; private final LlmProviderSettings settings;
    public QualitativeRatioScoringProvider(ChatCompletionGateway gateway,AssessmentPromptRegistry prompts,LlmProviderSettings settings) {
        this.gateway=Objects.requireNonNull(gateway); this.prompts=Objects.requireNonNull(prompts); this.settings=Objects.requireNonNull(settings);
    }
    @Override public void validateConfiguration(AssessmentExecutionManifest.ProviderStage stage,AssessmentExecutionManifest.Budget budget) {
        settings.validate(stage,budget);
        if(!QualitativeRatioContract.PROMPT_VERSION.equals(stage.promptVersion()))
            throw new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.VALIDATION,"Ratio scoring prompt differs from fixed configuration");
    }
    @Override public ScoringOutcome score(ScoringRequest request) {
        var prepared=prepare(request);
        return outcome(prepared,gateway.complete(prepared.request()));
    }
    @Override public RecordedChatCalls.Prepared prepare(ScoringRequest request) {
        var template=prompts.require(QualitativeRatioContract.PROMPT_VERSION);
        String user=QualitativeRatioContract.DATA_PREFIX+CanonicalHashing.canonicalJson(QualitativeRatioContract.request(request));
        var chat=new ChatRequest(AssessmentFailure.Stage.SCORING,request.scoringRequestId(),settings.model(),template.text(),user,
            template.responseSchemaVersion(),settings.maxOutputTokens());
        if(chat.promptChars()>settings.maxRequestChars()) throw new AssessmentFailure(AssessmentFailure.Stage.SCORING,AssessmentFailure.Kind.BUDGET,"Scoring prompt exceeds the character budget");
        return new RecordedChatCalls.Prepared(chat,template.name());
    }
    @Override public ScoringOutcome outcome(RecordedChatCalls.Prepared prepared,Completion completion) {
        var data=QualitativeRatioContract.requestData(prepared.request().userPrompt());
        return new ScoringOutcome(QualitativeRatioContract.parse(data,completion.text()),completion.text(),completion.requestSha256(),
            completion.modelVersion(),prepared.promptVersion(),completion.wire());
    }
}
