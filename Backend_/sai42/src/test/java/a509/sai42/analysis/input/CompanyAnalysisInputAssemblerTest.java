package a509.sai42.analysis.input;
import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
class CompanyAnalysisInputAssemblerTest {
    CompanyProfileQueryService profiles=mock(CompanyProfileQueryService.class);
    CompanyAnalysisInputAssembler assembler=new CompanyAnalysisInputAssembler(profiles);
    UUID company=UUID.randomUUID(),revision=UUID.randomUUID(),evidenceId=UUID.randomUUID();Instant basisAt=Instant.parse("2026-11-02T00:00:00Z");
    void stub(DataBasis basis,String source) {
        var item=new ProfileItem(UUID.randomUUID(),"annualRevenue",Map.of("fiscalYear",2025,"consolidation","OFS"),100,source,null,"MEMBER_CONFIRMED",List.of(evidenceId));
        var profile=new CompanyProfileSnapshot(company,basis,revision,2,"a".repeat(64),basisAt,List.of(item),List.of(),"2026-11-01.v3",List.of());
        when(profiles.findProfile(company,basis,revision)).thenReturn(Optional.of(profile));
        when(profiles.findPerformanceSnapshot(company,basis,revision)).thenReturn(Optional.of(new PerformanceSnapshot(company,basis,revision,2,basisAt,List.of(),List.of())));
        // BE1 근거 고정 본문(11-08): 회원 입력 근거, 받은 canonicalText 그대로 sha256
        doAnswer(call -> call.<java.util.Collection<UUID>>getArgument(3).stream()
            .map(id -> text(id,"annualRevenue\n{}\n100")).toList()).when(profiles).findRevisionEvidence(any(),any(),any(),any());
    }
    static RevisionEvidence text(UUID id,String canonical) {
        return new RevisionEvidence(id,RevisionEvidence.Status.FOUND,new RevisionEvidence.Content("OTHER","annualRevenue","annualRevenue",
            Map.of(),100,canonical,canonical==null?"f".repeat(64):FixedRevisionEvidence.sha256(canonical),
            new RevisionEvidence.Source(RevisionEvidence.Kind.MEMBER_INPUT,null,null,UUID.randomUUID(),null,null,null,null)));
    }
    @Test void evidenceWithoutAVerifiableTextIsNotUsedAsFixedInput() {
        stub(DataBasis.COMPANY_SHARED,"USER_SUPPLEMENT");
        when(profiles.findEvidenceAvailability(any(),any(),any(),any())).thenReturn(List.of(new EvidenceAvailability(evidenceId,EvidenceAvailability.Status.AVAILABLE,EvidenceAvailability.SourceStatus.AVAILABLE,null)));
        doReturn(List.of(text(evidenceId,null))).when(profiles).findRevisionEvidence(any(),any(),any(),any());
        var input=assembler.assemble(company,DataBasis.COMPANY_SHARED,revision,2);
        assertTrue(input.usableEvidenceIds().isEmpty());assertTrue(input.evidenceTexts().isEmpty());
        doReturn(null).when(profiles).findRevisionEvidence(any(),any(),any(),any());
        assertThrows(IllegalStateException.class,()->assembler.assemble(company,DataBasis.COMPANY_SHARED,revision,2));
    }
    @Test void onlyFrozenRevisionIsReadAndOnlyUsableEvidenceIsReturned() {
        stub(DataBasis.COMPANY_SHARED,"USER_SUPPLEMENT");
        when(profiles.findEvidenceAvailability(any(),any(),any(),any())).thenReturn(List.of(new EvidenceAvailability(evidenceId,EvidenceAvailability.Status.AVAILABLE,EvidenceAvailability.SourceStatus.AVAILABLE,null)));
        var input=assembler.assemble(company,DataBasis.COMPANY_SHARED,revision,2);
        assertEquals(Set.of(evidenceId),input.usableEvidenceIds());assertEquals(2025,input.profile().items("annualRevenue").getFirst().scope().get("fiscalYear"));
        assertEquals("annualRevenue\n{}\n100",input.evidenceTexts().get(evidenceId).content().canonicalText());
        verify(profiles,never()).findLatestProfile(any(),any());verify(profiles,never()).findPerformanceRecords(any(),any());
    }
    @Test void lookupFailureDoesNotBecomeEmptyEvidenceOrZeroScore() {
        stub(DataBasis.COMPANY_SHARED,"USER_SUPPLEMENT");when(profiles.findEvidenceAvailability(any(),any(),any(),any())).thenThrow(new IllegalStateException("unavailable"));
        assertThrows(IllegalStateException.class,()->assembler.assemble(company,DataBasis.COMPANY_SHARED,revision,2));
    }
    @Test void staleAndWrongScopeInputsAreRejected() {
        stub(DataBasis.PUBLIC_ONLY,"COMPANY_DOCUMENT");assertThrows(IllegalStateException.class,()->assembler.assemble(company,DataBasis.PUBLIC_ONLY,revision,2));
        stub(DataBasis.COMPANY_SHARED,"USER_SUPPLEMENT");assertThrows(IllegalStateException.class,()->assembler.assemble(company,DataBasis.COMPANY_SHARED,revision,3));
    }
    @Test void incompleteOrForeignEvidenceResponseIsNotAccepted() {
        stub(DataBasis.COMPANY_SHARED,"USER_SUPPLEMENT");when(profiles.findEvidenceAvailability(any(),any(),any(),any())).thenReturn(List.of());
        assertThrows(IllegalStateException.class,()->assembler.assemble(company,DataBasis.COMPANY_SHARED,revision,2));
        when(profiles.findEvidenceAvailability(any(),any(),any(),any())).thenReturn(List.of(new EvidenceAvailability(UUID.randomUUID(),EvidenceAvailability.Status.NOT_FOUND,null,null)));
        assertThrows(IllegalStateException.class,()->assembler.assemble(company,DataBasis.COMPANY_SHARED,revision,2));
    }
}
