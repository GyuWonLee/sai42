package a509.sai42.analysis.llm.api;

import java.math.BigDecimal;
import java.util.*;

/**
 * Stage-1 result in the contract shape (리랭커 미사용 구조 4.2, extraction-response-v2): document read status, the four
 * candidate groups (eligibility / official / official bonus / task) and extraction coverage. Candidates only: neither
 * this model nor structural validation grants BE2 adoption.
 */
public record DocumentExtractionResponse(UUID requestId, String documentManifestHash, List<DocumentRead> documents,
                                         List<Candidate> candidates, List<String> extractionCoverage, List<String> unresolved,
                                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                                         ExtractionReview review) {
    public static final String SCHEMA_VERSION="extraction-response-v2";
    public enum ReadStatus { COMPLETE, PARTIAL, UNREADABLE }
    public enum Kind {
        ELIGIBILITY, OFFICIAL_QUANTITATIVE, OFFICIAL_QUALITATIVE, OFFICIAL_BONUS, TASK;
        public boolean official() { return this==OFFICIAL_QUANTITATIVE || this==OFFICIAL_QUALITATIVE || this==OFFICIAL_BONUS; }
    }
    public record DocumentRead(UUID documentId, ReadStatus status, String reason) {}
    public record Citation(UUID documentId, int page, String location, String quote) {}
    /**
     * @param maxScore originalPoints in the response: the source maximum copied verbatim (null when the source gives none)
     * @param method   source formula/method text, not a BE3 method code
     */
    public record Candidate(String candidateId, String parentId, Kind kind, String title, String detail,
                            BigDecimal maxScore, String unit, String method, List<Citation> citations) {
        public Candidate { citations=List.copyOf(citations); }
    }
    public DocumentExtractionResponse(UUID requestId, String documentManifestHash, List<DocumentRead> documents,
                                      List<Candidate> candidates, List<String> extractionCoverage,List<String> unresolved) {
        this(requestId,documentManifestHash,documents,candidates,extractionCoverage,unresolved,null);
    }
    public DocumentExtractionResponse(UUID requestId, String documentManifestHash, List<DocumentRead> documents,
                                      List<Candidate> candidates, List<String> unresolved) {
        this(requestId,documentManifestHash,documents,candidates,List.of(),unresolved);
    }
    public DocumentExtractionResponse { documents=List.copyOf(documents);candidates=List.copyOf(candidates);
        extractionCoverage=List.copyOf(extractionCoverage);unresolved=List.copyOf(unresolved); }
    public List<Candidate> candidates(Kind kind) { return candidates.stream().filter(c->c.kind()==kind).toList(); }
    public String checksum() { return CanonicalHashing.sha256(this); }
}
