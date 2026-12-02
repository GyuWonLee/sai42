package a509.sai42.analysis;

import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.analysis.api.AnalysisEvidenceAccess.Scope;
import a509.sai42.analysis.service.CompanyAnalysisEvidenceAccess;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.*;
import a509.sai42.company.api.EvidenceAvailability.Status;
import a509.sai42.company.api.EvidenceAvailability.SourceStatus;

class CompanyAnalysisEvidenceAccessTest {
    final MembershipQueryService memberships = mock(MembershipQueryService.class);
    final CompanyProfileQueryService profiles = mock(CompanyProfileQueryService.class);
    final CompanyAnalysisEvidenceAccess adapter = new CompanyAnalysisEvidenceAccess(memberships, profiles);
    final UUID user=UUID.randomUUID(), company=UUID.randomUUID(), revision=UUID.randomUUID();
    final UUID analysis=UUID.randomUUID(), result=UUID.randomUUID(), e1=UUID.randomUUID(), e2=UUID.randomUUID();
    final DataBasis basis=DataBasis.COMPANY_SHARED;
    @BeforeEach void authorize() {
        when(memberships.requirePublicViewer(user,company)).thenReturn(new PublicViewerAccess(user,company,CompanyRole.MEMBER,basis));
    }
    Scope scope() { return new Scope(analysis,revision,Map.of(result,Set.of(e1,e2))); }
    EvidenceAvailability available(UUID id) { return new EvidenceAvailability(id,Status.AVAILABLE,SourceStatus.AVAILABLE,null); }
    void response(List<EvidenceAvailability> rows) {
        when(profiles.findEvidenceAvailability(eq(company),eq(basis),eq(revision),anyCollection())).thenReturn(rows);
    }
    @Test void batchesDeduplicated056IdsByFrozenRevisionAndMatchesByIdNotResponseOrder() {
        UUID secondAnalysis=UUID.randomUUID(), secondResult=UUID.randomUUID();
        response(List.of(available(e2),available(e1)));
        var actual=adapter.readableResults(user,company,basis,List.of(scope(),
            new Scope(secondAnalysis,revision,Map.of(secondResult,Set.of(e1)))));
        assertEquals(Set.of(result),actual.get(analysis));
        assertEquals(Set.of(secondResult),actual.get(secondAnalysis));
        verify(profiles).findEvidenceAvailability(eq(company),eq(basis),eq(revision),
            argThat(ids -> ids.size()==2 && new HashSet<>(ids).equals(Set.of(e1,e2))));
        verifyNoMoreInteractions(profiles);
    }
    @ParameterizedTest @EnumSource(value=Status.class,names="AVAILABLE",mode=EnumSource.Mode.EXCLUDE)
    void anyUnavailableLinkHidesThePhraseButNotOtherResults(Status status) {
        SourceStatus source=status==Status.NOT_FOUND?null:status==Status.BLOCKED?SourceStatus.AVAILABLE:SourceStatus.valueOf(status.name());
        response(List.of(available(e1),new EvidenceAvailability(e2,status,source,"blocked")));
        UUID other=UUID.randomUUID();
        var actual=adapter.readableResults(user,company,basis,List.of(new Scope(analysis,revision,
            Map.of(result,Set.of(e1,e2),other,Set.of(e1)))));
        assertEquals(Set.of(other),actual.get(analysis));
    }
    @Test void malformedResponsesNeverProveAvailability() {
        List<List<EvidenceAvailability>> malformed=new ArrayList<>();
        malformed.add(null);
        malformed.add(List.of(available(e1)));
        malformed.add(List.of(available(e1),available(e1)));
        malformed.add(List.of(available(e1),available(UUID.randomUUID())));
        malformed.add(Arrays.asList(available(e1),null));
        for (var rows:malformed) {
            response(rows);
            assertTrue(adapter.readableResults(user,company,basis,List.of(scope())).get(analysis).isEmpty());
        }
    }
    @Test void missingProvenanceNeverCausesLookupOrExposure() {
        var actual=adapter.readableResults(user,company,basis,List.of(new Scope(analysis,revision,Map.of(result,Set.of()))));
        assertTrue(actual.get(analysis).isEmpty());
        verifyNoInteractions(profiles);
    }
    @Test void changedCallerBasisPreventsSharedEvidenceLookup() {
        when(memberships.requirePublicViewer(user,company)).thenReturn(
            new PublicViewerAccess(user,company,CompanyRole.ADMIN_CANDIDATE,DataBasis.PUBLIC_ONLY));
        assertTrue(adapter.readableResults(user,company,basis,List.of(scope())).isEmpty());
        verifyNoInteractions(profiles);
    }
    @Test void lookupFailureHidesOnlyThatRevisionAndNeverUsesLatestProfile() {
        UUID otherRevision=UUID.randomUUID(), otherAnalysis=UUID.randomUUID();
        when(profiles.findEvidenceAvailability(eq(company),eq(basis),eq(revision),anyCollection())).thenThrow(new IllegalStateException("offline"));
        when(profiles.findEvidenceAvailability(eq(company),eq(basis),eq(otherRevision),anyCollection())).thenReturn(List.of(available(e1)));
        var actual=adapter.readableResults(user,company,basis,List.of(scope(),new Scope(otherAnalysis,otherRevision,Map.of(result,Set.of(e1)))));
        assertTrue(actual.get(analysis).isEmpty());
        assertEquals(Set.of(result),actual.get(otherAnalysis));
        verify(profiles,never()).findLatestProfile(any(),any());
    }
    @Test void emptyBatchDoesNotCallDependencies() {
        assertTrue(adapter.readableResults(user,company,basis,List.of()).isEmpty());
        verifyNoInteractions(memberships,profiles);
    }

    /** FE 11-10: 근거는 출처와 기준일까지만 준다. 제목·값·원문은 내보내지 않는다. */
    @Test void evidenceSourcesGiveOnlySourceAndBasisDate() {
        var observed=java.time.Instant.parse("2026-10-19T16:30:00Z"); // KST 10월 20일 01:30
        var publicSource=new RevisionEvidence(e1,RevisionEvidence.Status.FOUND,new RevisionEvidence.Content("LICENSE","업종 등록","industryCodes",Map.of(),"1468",
            "t","h".repeat(64),new RevisionEvidence.Source(RevisionEvidence.Kind.PUBLIC_SOURCE,"G2B_VENDOR",observed,null,null,null,null,null)));
        when(profiles.findRevisionEvidence(eq(company),eq(basis),eq(revision),anyCollection())).thenReturn(List.of(publicSource,RevisionEvidence.notFound(e2)));

        var sources=adapter.evidenceSources(company,basis,revision,Set.of(e1,e2));

        assertEquals(Map.of(e1,new a509.sai42.analysis.api.AnalysisEvidenceAccess.EvidenceSource("PUBLIC_SOURCE","G2B_VENDOR",java.time.LocalDate.of(2026,10,20))),sources);
        assertEquals(Map.of(),adapter.evidenceSources(company,basis,revision,Set.of()));
        when(profiles.findRevisionEvidence(eq(company),eq(basis),eq(revision),anyCollection())).thenThrow(new IllegalStateException("조회 장애"));
        assertEquals(Map.of(),adapter.evidenceSources(company,basis,revision,Set.of(e1)));
    }
}
