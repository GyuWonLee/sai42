package a509.sai42.analysis.service;

import java.util.*;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import a509.sai42.analysis.api.AnalysisEvidenceAccess;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.EvidenceAvailability;
import a509.sai42.company.api.MembershipQueryService;

/** Current evidence is read separately from the immutable profile snapshot (BE1 contract 265ca43). */
@Component
public class CompanyAnalysisEvidenceAccess implements AnalysisEvidenceAccess {
    private final MembershipQueryService memberships;
    private final CompanyProfileQueryService profiles;

    public CompanyAnalysisEvidenceAccess(MembershipQueryService memberships, CompanyProfileQueryService profiles) {
        this.memberships = memberships;
        this.profiles = profiles;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, Set<UUID>> readableResults(UUID userId, UUID companyId, DataBasis basis, List<Scope> scopes) {
        if (scopes.isEmpty()) return Map.of();
        var access = memberships.requirePublicViewer(userId, companyId);
        if (access.dataBasis() != basis) return Map.of();

        Map<UUID, Set<UUID>> idsByRevision = new LinkedHashMap<>();
        for (Scope scope : scopes) {
            if (scope.profileRevisionId() == null) continue;
            var ids = idsByRevision.computeIfAbsent(scope.profileRevisionId(), ignored -> new TreeSet<>());
            scope.linkedProfileEvidenceIds().values().stream().filter(Objects::nonNull)
                .forEach(linked -> linked.stream().filter(Objects::nonNull).forEach(ids::add));
        }
        Map<UUID, Set<UUID>> availableByRevision = new HashMap<>();
        for (var entry : idsByRevision.entrySet()) {
            if (entry.getValue().isEmpty()) continue;
            try {
                var response = profiles.findEvidenceAvailability(companyId, basis, entry.getKey(), List.copyOf(entry.getValue()));
                availableByRevision.put(entry.getKey(), availableIds(entry.getValue(), response));
            } catch (RuntimeException failure) {
                // A failed lookup is not deletion and never changes persisted analysis/evidence.
                availableByRevision.put(entry.getKey(), Set.of());
            }
        }
        Map<UUID, Set<UUID>> readable = new HashMap<>();
        for (Scope scope : scopes) {
            var available = availableByRevision.getOrDefault(scope.profileRevisionId(), Set.of());
            Set<UUID> results = new HashSet<>();
            scope.linkedProfileEvidenceIds().forEach((result, linked) -> {
                // Empty provenance is not proof of public or usable company information.
                if (result != null && linked != null && !linked.isEmpty() && linked.stream().noneMatch(Objects::isNull)
                    && available.containsAll(linked)) results.add(result);
            });
            readable.put(scope.analysisId(), Set.copyOf(results));
        }
        return Map.copyOf(readable);
    }

    private static final java.time.ZoneId KST = java.time.ZoneId.of("Asia/Seoul");

    @Override
    @Transactional(readOnly = true)
    public Map<UUID, EvidenceSource> evidenceSources(UUID companyId, DataBasis basis, UUID profileRevisionId, Set<UUID> profileEvidenceIds) {
        if (profileRevisionId == null || profileEvidenceIds == null || profileEvidenceIds.isEmpty()) return Map.of();
        Map<UUID, EvidenceSource> sources = new HashMap<>();
        List<UUID> ids = profileEvidenceIds.stream().filter(Objects::nonNull).sorted().toList();
        try {
            for (int from = 0; from < ids.size(); from += CompanyProfileQueryService.MAX_REVISION_EVIDENCE) {
                var chunk = ids.subList(from, Math.min(ids.size(), from + CompanyProfileQueryService.MAX_REVISION_EVIDENCE));
                for (var found : profiles.findRevisionEvidence(companyId, basis, profileRevisionId, chunk)) {
                    if (found == null || found.content() == null || found.content().source() == null) continue;
                    var source = found.content().source();
                    sources.put(found.revisionEvidenceId(), new EvidenceSource(source.kind() == null ? null : source.kind().name(),
                        source.sourceCode(), source.observedAt() == null ? null : source.observedAt().atZone(KST).toLocalDate(),
                        evidenceName(found.content())));
                }
            }
        } catch (RuntimeException failure) {
            // 출처 표시는 부가 정보다. 조회 장애로 분석 상세 전체를 실패시키지 않는다.
            return Map.of();
        }
        return Map.copyOf(sources);
    }
    /** 근거 이름: 값에 이름(title)이 있으면(특허명 등) 그것, 수행 이력 근거면 제목의 ":" 뒤(과제명). 없으면 null. */
    static String evidenceName(a509.sai42.company.api.RevisionEvidence.Content content) {
        if (content == null) return null;
        if (content.value() instanceof Map<?, ?> value && value.get("title") instanceof String title && !title.isBlank()) return title.strip();
        String title = content.title();
        if ("PROJECT_EXPERIENCE".equals(content.evidenceType()) && title != null) {
            int colon = title.indexOf(": ");
            if (colon >= 0 && !title.substring(colon + 2).isBlank()) return title.substring(colon + 2).strip();
        }
        return null;
    }
    private Set<UUID> availableIds(Set<UUID> requested, List<EvidenceAvailability> response) {
        if (response == null || response.size() != requested.size()) return Set.of();
        Set<UUID> seen = new HashSet<>();
        Set<UUID> available = new HashSet<>();
        for (var item : response) {
            if (item == null || !requested.contains(item.revisionEvidenceId()) || !seen.add(item.revisionEvidenceId())) {
                return Set.of();
            }
            if (item.status() == EvidenceAvailability.Status.AVAILABLE
                && item.sourceStatus() == EvidenceAvailability.SourceStatus.AVAILABLE && item.reason() == null) {
                available.add(item.revisionEvidenceId());
            }
        }
        return Set.copyOf(available);
    }
}
