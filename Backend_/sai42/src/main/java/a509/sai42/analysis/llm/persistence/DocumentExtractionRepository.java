package a509.sai42.analysis.llm.persistence;

import java.util.*;
import a509.sai42.analysis.llm.api.*;

/** Durable claim implementation is required before runtime wiring. No default in-memory production bean. */
public interface DocumentExtractionRepository {
    enum State { CLAIMED, RECEIVED, VALIDATED, REVIEW_REQUIRED, REJECTED, UNKNOWN }
    record Saved(DocumentExtractionResponse response, String inputChecksum, String configurationChecksum) {}
    Optional<Saved> findValidated(String inputChecksum, String configurationChecksum);
    /** Atomic ownership; false also covers in-flight/UNKNOWN calls. Expiry alone must not permit paid replay. */
    boolean claim(UUID requestId, String inputChecksum, String configurationChecksum);
    void transition(UUID requestId, State state, DocumentExtractionResponse response);
}
