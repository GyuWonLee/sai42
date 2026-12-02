package a509.sai42.analysis.api;

import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import a509.sai42.common.domain.DataBasis;

/**
 * BE3 consumer port backed by BE1's confirmed 056-ID current-evidence contract.
 * Return a result ID only when ALL linked evidence passes the finalization predicate:
 * AVAILABLE, supplement ACTIVE, document not DELETED, company/frozen-profile match,
 * current access, plus current caller permission. Failure/unknown must not return the ID.
 * A missing 105 link never proves that a result is public.
 */
public interface AnalysisEvidenceAccess {
    Map<UUID,Set<UUID>> readableResults(UUID userId, UUID companyId, DataBasis basis, List<Scope> scopes);
    record Scope(UUID analysisId, UUID profileRevisionId, Map<UUID,Set<UUID>> linkedProfileEvidenceIds) {}
    /**
     * 근거(056 ID)의 출처·기준일과 근거 이름(11-17: "근거 있음"인데 무엇이 근거인지 화면에서 알 수 없어 이름까지 준다. 금액·본문은 주지 않는다).
     * 호출자는 읽을 수 있다고 확인된 결과의 근거 ID만 넘긴다. 찾지 못한 ID는 맵에 없다. 기본 구현은 없음.
     */
    default Map<UUID,EvidenceSource> evidenceSources(UUID companyId, DataBasis basis, UUID profileRevisionId, Set<UUID> profileEvidenceIds) {
        return Map.of();
    }
    /**
     * @param kind       PUBLIC_SOURCE(공공 원천), MEMBER_INPUT(회원 입력), DOCUMENT_REVIEW(회원이 확인한 문서)
     * @param sourceCode 공공 원천의 출처 유형(예: G2B_VENDOR). 회원 자료면 null
     * @param basisDate  공공 원천을 관측한 날(KST). 회원 자료면 null
     * @param name       근거 이름(특허명·수행 과제명). 이름이 따로 없는 근거(조달업체 등록정보 항목 등)는 null
     */
    record EvidenceSource(String kind, String sourceCode, java.time.LocalDate basisDate, String name) {
        public EvidenceSource(String kind, String sourceCode, java.time.LocalDate basisDate) { this(kind, sourceCode, basisDate, null); }
    }
}
