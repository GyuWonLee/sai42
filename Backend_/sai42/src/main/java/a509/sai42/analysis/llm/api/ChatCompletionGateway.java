package a509.sai42.analysis.llm.api;
import java.util.*;
/** Lowest-level provider port: one prompt in, one raw completion out. No retries, no memory, no streaming. */
public interface ChatCompletionGateway {
    Completion complete(ChatRequest request);
    record ChatRequest(AssessmentFailure.Stage stage,UUID requestId,String model,String systemPrompt,String userPrompt,String responseSchemaVersion,int maxOutputTokens) {
        public ChatRequest { Objects.requireNonNull(stage); Objects.requireNonNull(requestId);
            if(model==null || model.isBlank() || systemPrompt==null || systemPrompt.isBlank() || userPrompt==null || userPrompt.isBlank()
                || responseSchemaVersion==null || responseSchemaVersion.isBlank() || maxOutputTokens<=0) throw new IllegalArgumentException("chat request"); }
        public int promptChars() { return systemPrompt.length()+userPrompt.length(); }
    }
    /** requestSha256 is the hash of the exact body sent; completeOutput is false when the provider reports truncation. */
    record WirePayload(String exactRequest,String providerEnvelope) {
        public WirePayload { Objects.requireNonNull(exactRequest);Objects.requireNonNull(providerEnvelope); }
        @Override public String toString() { return "WirePayload[private]"; }
    }
    record Completion(String text,String finishReason,String modelVersion,Integer promptTokens,Integer completionTokens,String requestSha256,String providerRequestId,WirePayload wire) {
        public Completion(String text,String finishReason,String modelVersion,Integer promptTokens,Integer completionTokens,String requestSha256,String providerRequestId) {
            this(text,finishReason,modelVersion,promptTokens,completionTokens,requestSha256,providerRequestId,null);
        }
        public Completion { Objects.requireNonNull(text); if(!CanonicalHashing.isSha256Hex(requestSha256)) throw new IllegalArgumentException("requestSha256");
            if(wire!=null && !a509.sai42.common.idempotency.RequestHasher.sha256(wire.exactRequest()).equals(requestSha256)) throw new IllegalArgumentException("Wire hash mismatch");
            if(modelVersion==null || modelVersion.isBlank()) throw new IllegalArgumentException("modelVersion"); }
        @Override public String toString() { return "Completion[requestSha256="+requestSha256+"]"; }
    }
}
