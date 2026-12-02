package a509.sai42.analysis.llm.persistence;
import java.util.*;
import a509.sai42.analysis.llm.api.AssessmentFailure;
/** Private store for exact request bodies and raw responses. Never a log line, never an FE error body. */
public interface AssessmentArtifactStore {
    record Artifact(UUID analysisId,AssessmentFailure.Stage stage,UUID requestId,String requestSha256,String requestBody,String rawResponse,
                    String modelVersion,String promptVersion,String modelContent) {
        public Artifact(UUID analysisId,AssessmentFailure.Stage stage,UUID requestId,String requestSha256,String requestBody,String rawResponse,String modelVersion,String promptVersion) {
            this(analysisId,stage,requestId,requestSha256,requestBody,rawResponse,modelVersion,promptVersion,null);
        }
        public Artifact { Objects.requireNonNull(analysisId); Objects.requireNonNull(stage); Objects.requireNonNull(requestId);
            Objects.requireNonNull(requestSha256);
            if(requestBody!=null && !a509.sai42.common.idempotency.RequestHasher.sha256(requestBody).equals(requestSha256)) throw new IllegalArgumentException("Exact request hash mismatch");
            if(rawResponse==null && modelContent==null) throw new IllegalArgumentException("No response material"); }
        @Override public String toString() { return "Artifact[requestId="+requestId+", stage="+stage+"]"; }
    }
    record ArtifactRef(String value) { public ArtifactRef { if(value==null || value.isBlank()) throw new IllegalArgumentException("artifact ref"); } }
    ArtifactRef store(Artifact artifact);
}
