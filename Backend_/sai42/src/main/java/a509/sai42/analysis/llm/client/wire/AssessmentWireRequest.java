package a509.sai42.analysis.llm.client.wire;
import java.util.UUID;
import a509.sai42.common.idempotency.RequestHasher;
/** Private payload only. Deliberately excludes endpoint credentials and HTTP headers. */
public record AssessmentWireRequest(UUID requestId,String body,String sha256) {
    public AssessmentWireRequest {
        if(requestId==null || body==null || !RequestHasher.sha256(body).equals(sha256)) throw new IllegalArgumentException("Wire request identity");
    }
    @Override public String toString() { return "AssessmentWireRequest[requestId="+requestId+", sha256="+sha256+"]"; }
}
