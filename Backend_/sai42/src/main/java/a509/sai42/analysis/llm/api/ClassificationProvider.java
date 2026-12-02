package a509.sai42.analysis.llm.api;
import java.util.Objects;
/** Replacement point B. Common input in, common response out; the provider envelope stays inside the adapter. */
public interface ClassificationProvider {
    ClassificationOutcome classify(ClassificationInput input);
    default void validateConfiguration(AssessmentExecutionManifest.ProviderStage stage,AssessmentExecutionManifest.Budget budget) {}
    /** 원장 경로(11-11): 요청만 만든다. 보내는 일은 {@link RecordedChatCalls}가 한다. */
    default RecordedChatCalls.Prepared prepare(ClassificationInput input) {
        throw new UnsupportedOperationException("This classification provider has no recorded path");
    }
    /** 원장 경로(11-11): 원장에 보관된 응답을 해석한다. */
    default ClassificationOutcome outcome(RecordedChatCalls.Prepared prepared,ChatCompletionGateway.Completion completion) {
        throw new UnsupportedOperationException("This classification provider has no recorded path");
    }
    record ClassificationOutcome(ClassificationResponse response,String rawResponse,String requestSha256,String modelVersion,String promptVersion,ChatCompletionGateway.WirePayload wire) {
        public ClassificationOutcome(ClassificationResponse response,String rawResponse,String requestSha256,String modelVersion,String promptVersion) {
            this(response,rawResponse,requestSha256,modelVersion,promptVersion,null);
        }
        public ClassificationOutcome { Objects.requireNonNull(response); Objects.requireNonNull(rawResponse);
            if(!CanonicalHashing.isSha256Hex(requestSha256)) throw new IllegalArgumentException("requestSha256");
            if(modelVersion==null || modelVersion.isBlank() || promptVersion==null || promptVersion.isBlank()) throw new IllegalArgumentException("versions"); }
    }
}
