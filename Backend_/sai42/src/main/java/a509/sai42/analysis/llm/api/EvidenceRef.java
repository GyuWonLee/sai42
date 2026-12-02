package a509.sai42.analysis.llm.api;
import java.util.*;
/**
 * Identity of one transmitted evidence fragment: ledger ID plus the exact fragment and text hash that was sent.
 * A ledger ID alone never authorises other fragments of the same evidence (리랭커 미사용 구조 4.2).
 */
public record EvidenceRef(EvidenceDomain domain,UUID evidenceId,String fragmentId,String textSha256) implements Comparable<EvidenceRef> {
    public EvidenceRef {
        Objects.requireNonNull(domain); Objects.requireNonNull(evidenceId);
        if(fragmentId==null || fragmentId.isBlank()) throw new IllegalArgumentException("fragmentId required");
        if(textSha256==null || !textSha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("textSha256 must be lower-case sha256 hex");
    }
    public String key() { return domain+":"+evidenceId+":"+fragmentId+":"+textSha256; }
    @Override public int compareTo(EvidenceRef other) { return key().compareTo(other.key()); }
    /** Sorted, duplicate-free copy so hashed structures stay deterministic. */
    public static List<EvidenceRef> sorted(Collection<EvidenceRef> refs) {
        if(refs==null) return List.of();
        return List.copyOf(new TreeSet<>(refs));
    }
}
