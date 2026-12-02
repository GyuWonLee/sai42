package a509.sai42.analysis.input;
import java.util.*;
import org.springframework.stereotype.Component;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.*;
/** Frozen inputs and mutable current evidence are deliberately separate. Lookup failure propagates. */
@Component
public class CompanyAnalysisInputAssembler {
    private final CompanyProfileQueryService profiles;
    public CompanyAnalysisInputAssembler(CompanyProfileQueryService profiles) { this.profiles=profiles; }
    /**
     * @param usableEvidenceIds 지금 사용 가능하고(BE1 가용성) 고정 본문 해시까지 확인한 근거
     * @param evidenceTexts     그 근거의 고정 본문(BE1 {@code findRevisionEvidence}, {@link FixedRevisionEvidence#verify} 통과분)
     */
    public record Input(CompanyProfileSnapshot profile,PerformanceSnapshot performance,Set<UUID> usableEvidenceIds,
                        Map<UUID,FixedRevisionEvidence> evidenceTexts) {
        public Input { usableEvidenceIds=Set.copyOf(usableEvidenceIds); evidenceTexts=Map.copyOf(evidenceTexts); }
        public Input(CompanyProfileSnapshot profile,PerformanceSnapshot performance,Set<UUID> usableEvidenceIds) {
            this(profile,performance,usableEvidenceIds,Map.of());
        }
    }
    public Input assemble(UUID company,DataBasis basis,UUID revision,long version) {
        var profile=profiles.findProfile(company,basis,revision).orElseThrow(()->new IllegalStateException("Frozen profile unavailable"));
        var performance=profiles.findPerformanceSnapshot(company,basis,revision).orElseThrow(()->new IllegalStateException("Frozen records unavailable"));
        if(!company.equals(profile.companyId()) || profile.dataBasis()!=basis || !revision.equals(profile.revisionId()) || profile.profileVersion()!=version
            || !company.equals(performance.companyId()) || performance.dataBasis()!=basis || !revision.equals(performance.revisionId())
            || performance.profileVersion()!=version || !profile.basisAt().equals(performance.basisAt())) throw new IllegalStateException("Frozen input identity mismatch");
        if(basis==DataBasis.PUBLIC_ONLY && (profile.items().stream().anyMatch(item->privateSource(item.sourceType()))
            || performance.records().stream().anyMatch(record->privateSource(record.sourceType()))
            || performance.sourceCoverage().stream().anyMatch(coverage->privateSource(coverage.source()))))
            throw new IllegalStateException("Private source in PUBLIC_ONLY input");
        Set<UUID> requested=new TreeSet<>();
        profile.items().forEach(item->requested.addAll(item.evidenceIds()));
        performance.records().forEach(record->requested.addAll(record.evidenceIds()));
        var usable=usableEvidence(company,basis,revision,requested);
        var texts=evidenceTexts(company,basis,revision,usable);
        // 범위 밖(NOT_FOUND)·해시 입력이 없는 옛 근거(검증 불가)는 고정 입력 근거로 쓰지 않는다
        Set<UUID> verified=new HashSet<>(usable); verified.retainAll(texts.keySet());
        return new Input(profile,performance,verified,texts);
    }

    /**
     * 근거 고정 본문(BE1 11-08 확정 DTO)을 100개씩 읽어 순서·해시·종류별 칸·근거 범위를 검증한다. 계약 위반은 전체 거절,
     * NOT_FOUND·검증 불가는 결과에서 빠진다.
     */
    public Map<UUID,FixedRevisionEvidence> evidenceTexts(UUID company,DataBasis basis,UUID revision,Set<UUID> ids) {
        if(ids.isEmpty()) return Map.of();
        List<UUID> sorted=ids.stream().sorted().toList();
        Map<UUID,FixedRevisionEvidence> result=new HashMap<>();
        for(int from=0;from<sorted.size();from+=FixedRevisionEvidence.MAX_IDS) {
            var chunk=sorted.subList(from,Math.min(sorted.size(),from+FixedRevisionEvidence.MAX_IDS));
            var response=profiles.findRevisionEvidence(company,basis,revision,chunk);
            if(response==null) throw new IllegalStateException("Evidence text response missing");
            var verified=FixedRevisionEvidence.verify(basis,chunk,response.stream().map(RevisionEvidenceMapper::map).toList());
            verified.verified().forEach(e->result.put(e.revisionEvidenceId(),e));
        }
        return Map.copyOf(result);
    }

    /** Recheck an already fixed set without rereading or replacing the frozen profile. */
    public Set<UUID> usableEvidence(UUID company, DataBasis basis, UUID revision, Set<UUID> requested) {
        if (requested.isEmpty()) return Set.of();
        var found=profiles.findEvidenceAvailability(company,basis,revision,requested.stream().sorted().toList());
        if(found==null || found.size()!=requested.size()) throw new IllegalStateException("Incomplete evidence response");
        Set<UUID> seen=new HashSet<>(),usable=new HashSet<>();
        for(var value:found) {
            if(value==null || !requested.contains(value.revisionEvidenceId()) || !seen.add(value.revisionEvidenceId()))
                throw new IllegalStateException("Evidence response identity mismatch");
            if(value.usable()) usable.add(value.revisionEvidenceId());
        }
        return Set.copyOf(usable);
    }
    private boolean privateSource(String source) {
        return Set.of("USER_SUPPLEMENT","USER_INPUT","COMPANY_DOCUMENT").contains(source);
    }
}
