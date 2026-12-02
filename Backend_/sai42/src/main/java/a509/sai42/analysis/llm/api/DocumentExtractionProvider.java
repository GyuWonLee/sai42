package a509.sai42.analysis.llm.api;

public interface DocumentExtractionProvider {
    AssessmentExecutionManifest.ProviderStage configuration();
    Outcome extract(DocumentExtractionInput input);
    record Outcome(DocumentExtractionResponse response, String exactRequest, String requestSha256,
                   String providerEnvelope, String content, String providerRequestId, String modelVersion,
                   String promptVersion) {
        public Outcome {
            java.util.Objects.requireNonNull(response);java.util.Objects.requireNonNull(providerEnvelope);java.util.Objects.requireNonNull(content);
            if(exactRequest==null || !a509.sai42.common.idempotency.RequestHasher.sha256(exactRequest).equals(requestSha256)
                || modelVersion==null || modelVersion.isBlank() || promptVersion==null || promptVersion.isBlank()) throw new IllegalArgumentException("Invalid extraction outcome");
        }
    }
}
