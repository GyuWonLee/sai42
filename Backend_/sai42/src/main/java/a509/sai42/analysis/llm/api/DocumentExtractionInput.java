package a509.sai42.analysis.llm.api;

import java.util.*;
import a509.sai42.common.domain.DataBasis;

/**
 * Stage-1 input: notice/RFP documents only (계약 4.1·4.2). Company data is never attached to the extraction call;
 * the frozen company projection enters at stage 2 together with the extracted criteria.
 */
public record DocumentExtractionInput(UUID requestId, UUID analysisId, UUID companyId, DataBasis dataBasis,
                                      UUID profileRevisionId, UUID noticeVersionId, List<AssessmentDocument> documents) {
    public DocumentExtractionInput {
        Objects.requireNonNull(requestId);Objects.requireNonNull(analysisId);Objects.requireNonNull(companyId);
        Objects.requireNonNull(dataBasis);Objects.requireNonNull(profileRevisionId);Objects.requireNonNull(noticeVersionId);
        documents=documents.stream().sorted(Comparator.comparing(AssessmentDocument::documentId)).toList();
        if(documents.isEmpty() || documents.stream().map(AssessmentDocument::documentId).distinct().count()!=documents.size()
            || documents.stream().anyMatch(d->!noticeVersionId.equals(d.noticeVersionId()))) throw new IllegalArgumentException("Extraction input mismatch");
    }
    public String documentManifestHash() { return CanonicalHashing.sha256(documents.stream().map(AssessmentDocument::identity).toList()); }
    /** Stable semantic identity excludes signed URL expiry/query; wire request SHA is recorded separately. */
    public String checksum() { return CanonicalHashing.sha256(Map.of("analysisId",analysisId,"companyId",companyId,"basis",dataBasis,
        "profileRevisionId",profileRevisionId,"noticeVersionId",noticeVersionId,"documents",documentManifestHash())); }
    @Override public String toString() { return "DocumentExtractionInput[requestId="+requestId+", contents=REDACTED]"; }
}
