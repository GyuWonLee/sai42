package a509.sai42.analysis.llm.api;
import java.util.*;
import a509.sai42.common.idempotency.RequestHasher;
/** One evidence fragment the caller is allowed to send. The text hash in the ref must match the text exactly. */
public record AllowedEvidence(EvidenceRef ref,String text,String sourceType,Map<String,Object> scope,String locator) {
    public AllowedEvidence {
        Objects.requireNonNull(ref); Objects.requireNonNull(sourceType);
        if(text==null || text.isBlank()) throw new IllegalArgumentException("Evidence text required");
        if(!RequestHasher.sha256(text).equals(ref.textSha256())) throw new IllegalArgumentException("Evidence text does not match its hash");
        scope=scope==null?Map.of():Collections.unmodifiableMap(new TreeMap<>(scope));
    }
    public static EvidenceRef ref(EvidenceDomain domain,UUID evidenceId,String fragmentId,String text) {
        return new EvidenceRef(domain,evidenceId,fragmentId,RequestHasher.sha256(Objects.requireNonNull(text)));
    }
}
