package a509.sai42.analysis.llm.api;
import java.util.Objects;
/** What was included, omitted or left unprocessed, and why. Omission is never reported as a complete survey. */
public record CoverageNote(Kind kind,String subject,String reason,int count) {
    public enum Kind { INCLUDED, OMITTED, UNPROCESSED }
    public CoverageNote {
        Objects.requireNonNull(kind);
        if(subject==null || subject.isBlank() || reason==null || reason.isBlank()) throw new IllegalArgumentException("Coverage note needs subject and reason");
        if(count<0) throw new IllegalArgumentException("Negative coverage count");
    }
}
