package a509.sai42.analysis.llm.client.wire;
import java.util.Objects;
import java.util.UUID;
import a509.sai42.analysis.llm.api.AssessmentFailure;
import a509.sai42.analysis.llm.persistence.AssessmentWireStore;
/** Mandatory private store boundary; failed writes never fall back to ordinary logs or another paid call. */
public final class AssessmentWireRecorder {
    private final AssessmentWireStore store;
    public AssessmentWireRecorder(AssessmentWireStore store) { this.store=Objects.requireNonNull(store); }
    public void beforeSend(AssessmentWireRequest request,AssessmentFailure.Stage stage) {
        try { store.beforeSend(request.requestId(),request.body(),request.sha256()); }
        catch(RuntimeException ex) { throw failure(stage); }
    }
    public String received(UUID requestId, int status, byte[] body, AssessmentFailure.Stage stage) {
        byte[] envelope = body == null ? new byte[0] : body;
        try { store.receivedBytes(requestId, status, envelope.clone()); }
        catch (RuntimeException ex) { throw failure(stage); }
        try { return AssessmentWireStore.decodeBody(envelope); }
        catch (IllegalArgumentException ex) {
            throw new AssessmentFailure(stage, AssessmentFailure.Kind.MALFORMED, "Provider envelope is not UTF-8");
        }
    }
    private static AssessmentFailure failure(AssessmentFailure.Stage stage) {
        return new AssessmentFailure(stage,AssessmentFailure.Kind.TRANSPORT,"Private wire recording failed; automatic resend is prohibited");
    }
}
