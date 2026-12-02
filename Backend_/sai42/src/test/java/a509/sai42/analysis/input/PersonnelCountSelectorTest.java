package a509.sai42.analysis.input;

import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import static org.junit.jupiter.api.Assertions.*;

class PersonnelCountSelectorTest {
    final UUID company=UUID.randomUUID(),revision=UUID.randomUUID(),evidence=UUID.randomUUID();
    final Instant at=Instant.parse("2026-11-03T00:00:00Z");
    ProfileItem nps(Object count,String month) {
        return new ProfileItem(UUID.randomUUID(),"npsSubscriberCount",Map.of("month",month),count,
            "NPS_WORKPLACE",LocalDate.parse("2026-10-01"),"PUBLIC_SOURCE_CONFIRMED",List.of(evidence));
    }
    ProfileItem representative(String basis,Object count,String date) {
        String source=switch(basis) {
            case "NPS_SUBSCRIBER" -> "NPS_WORKPLACE";
            case "SELF_REPORTED" -> "USER_SUPPLEMENT";
            default -> "G2B_VENDOR";
        };
        Map<String,Object> value=new LinkedHashMap<>();value.put("count",count);value.put("basis",basis);
        return new ProfileItem(UUID.randomUUID(),"employeeCount",Map.of(),value,source,
            date==null?null:LocalDate.parse(date),basis.equals("SELF_REPORTED")?"UNVERIFIED":"PUBLIC_SOURCE_CONFIRMED",List.of(evidence));
    }
    CompanyAnalysisInputAssembler.Input input(List<ProfileItem> items) {
        return input(items,DataBasis.COMPANY_SHARED,Set.of(evidence),at);
    }
    CompanyAnalysisInputAssembler.Input input(List<ProfileItem> items,DataBasis basis,Set<UUID> usable,Instant frozenAt) {
        return new CompanyAnalysisInputAssembler.Input(new CompanyProfileSnapshot(company,basis,revision,1,"a".repeat(64),frozenAt,items,List.of(),
            "2026-11-05.v6",List.of()),new PerformanceSnapshot(company,basis,revision,1,frozenAt,List.of(),List.of()),usable);
    }
    PersonnelCountSelector.Selection select(List<ProfileItem> items) { return new PersonnelCountSelector().select(input(items)); }

    @Test void frozenMemberRepresentativeWinsWithoutReapplyingNpsPriority() {
        var member=representative("SELF_REPORTED",65,"2026-11-02");
        for(var items:List.of(List.of(nps(51,"2026-10"),member),List.of(member,nps(51,"2026-10")))) {
            var selected=select(items);
            assertEquals(65L,selected.count());assertEquals(PersonnelCountSelector.Source.USER_SUPPLEMENT,selected.source());
            assertEquals("SELF_REPORTED",selected.countBasis());assertEquals("UNVERIFIED",selected.verificationStatus());
            assertEquals("USER_SUPPLEMENT",selected.sourceType());assertEquals(List.of(evidence),selected.evidenceIds());
        }
    }
    @Test void g2bRepresentativeIsNotOverriddenByMonthlyNps() {
        var selected=select(List.of(representative("G2B_REGISTERED",65,"2026-09-01"),nps(99,"2026-10")));
        assertEquals(65L,selected.count());assertEquals(PersonnelCountSelector.Source.G2B_VENDOR,selected.source());
        assertEquals(LocalDate.parse("2026-09-01"),selected.effectiveDate());
    }
    @Test void npsRepresentativePreservesFirstOccurrenceDateAndSingleWorkplaceLimit() {
        var selected=select(List.of(nps(51,"2026-10"),representative("NPS_SUBSCRIBER",51,"2026-07-31")));
        assertEquals(51L,selected.count());assertEquals("NPS_SUBSCRIBER",selected.countBasis());
        assertEquals("ONE_APPROVED_WORKPLACE",selected.countScope());
        assertEquals(LocalDate.parse("2026-07-31"),selected.effectiveDate());
        assertNull(selected.basisMonth(),"First occurrence date must not be invented as a latest observation month");
    }
    @Test void latestNpsMonthWithoutValueDoesNotResurrectEarlierMonthlyCount() {
        var selected=select(List.of(nps(51,"2026-09"),nps(null,"2026-10"),representative("G2B_REGISTERED",65,"2026-09-15")));
        assertEquals(PersonnelCountSelector.Source.G2B_VENDOR,selected.source());
        assertEquals(65L,selected.count());
    }
    @Test void rawMonthlyNpsAloneIsNotAnEmployeeRepresentative() {
        var selected=select(List.of(nps(51,"2026-10")));
        assertFalse(selected.usable());assertNull(selected.count());
    }
    @Test void zeroIsValidForAllRepresentativeSources() {
        for(String basis:List.of("NPS_SUBSCRIBER","G2B_REGISTERED","SELF_REPORTED")) {
            var selected=select(List.of(representative(basis,0,"2026-10-01")));
            assertTrue(selected.usable());assertEquals(0L,selected.count());
        }
    }
    @Test void memberEvidenceAndVerificationArePreservedWithoutPublicPromotion() {
        var member=representative("SELF_REPORTED",65,"2026-10-01");
        var confirmed=new ProfileItem(member.itemId(),member.field(),member.scope(),member.value(),member.sourceType(),member.effectiveDate(),
            "MEMBER_CONFIRMED",member.evidenceIds());
        assertEquals("MEMBER_CONFIRMED",select(List.of(confirmed)).verificationStatus());
        var projected=new AssessmentCompanyProjector().project(input(List.of(member,nps(999,"2026-10"))));
        assertTrue(projected.json().contains("UNVERIFIED"));assertTrue(projected.json().contains("SELF_REPORTED"));
        assertTrue(projected.json().contains("MEMBER_DECLARED_SCOPE"));assertTrue(projected.json().contains("2026-11-05.v6"));
        assertFalse(projected.json().contains("PUBLIC_SOURCE_CONFIRMED"));
        // JSON 전체 문자열에는 무작위 UUID가 들어 있어 "999" 포함 여부로 보지 않고, 선택된 값 필드로 확인한다
        assertEquals(65L,projected.personnel().count());assertEquals(PersonnelCountSelector.Source.USER_SUPPLEMENT,projected.personnel().source());
    }
    @Test void memberValueCannotEnterPublicOnlyProjection() {
        var value=new PersonnelCountSelector().select(input(List.of(representative("SELF_REPORTED",65,"2026-10-01")),
            DataBasis.PUBLIC_ONLY,Set.of(evidence),at));
        assertFalse(value.usable());assertNull(value.count());assertTrue(value.evidenceIds().isEmpty());
    }
    @Test void blockedRepresentativeDoesNotFallBackToHistoricalNps() {
        var value=new PersonnelCountSelector().select(input(List.of(representative("G2B_REGISTERED",65,"2026-10-01"),nps(51,"2026-10")),
            DataBasis.COMPANY_SHARED,Set.of(),at));
        assertFalse(value.usable());assertNull(value.count());
    }
    @Test void futureAndMissingDatesAreNotUsableAndComparisonUsesKst() {
        var selector=new PersonnelCountSelector();var kstBoundary=Instant.parse("2026-11-03T15:30:00Z");
        assertTrue(selector.select(input(List.of(representative("SELF_REPORTED",65,"2026-11-04")),DataBasis.COMPANY_SHARED,Set.of(evidence),kstBoundary)).usable());
        assertFalse(selector.select(input(List.of(representative("SELF_REPORTED",65,"2026-11-05")),DataBasis.COMPANY_SHARED,Set.of(evidence),kstBoundary)).usable());
        assertFalse(select(List.of(representative("G2B_REGISTERED",65,null))).usable());
    }
    @Test void invalidCountsDoNotTurnIntoZero() {
        List<Object> invalid=new ArrayList<>(List.of(-1,1.5,"65",new java.math.BigInteger("9223372036854775808")));invalid.add(null);
        for(Object count:invalid)assertNull(select(List.of(representative("G2B_REGISTERED",count,"2026-10-01"))).count());
    }
    @Test void unexpectedBasisSourceAndConflictAreRejected() {
        assertFalse(select(List.of(representative("OTHER",65,"2026-10-01"))).usable());
        var nps=representative("NPS_SUBSCRIBER",51,"2026-10-01");
        var mismatch=new ProfileItem(nps.itemId(),nps.field(),nps.scope(),nps.value(),"G2B_VENDOR",nps.effectiveDate(),nps.verificationStatus(),nps.evidenceIds());
        assertFalse(select(List.of(mismatch)).usable());
        var conflict=new ProfileItem(nps.itemId(),nps.field(),nps.scope(),nps.value(),nps.sourceType(),nps.effectiveDate(),nps.verificationStatus(),nps.evidenceIds(),ProfileItem.ResolutionStatus.CONFLICT);
        assertFalse(select(List.of(conflict)).usable());
    }
    @Test void duplicateOrScopedRepresentativesAreNotResolvedByDtoOrder() {
        var first=representative("SELF_REPORTED",65,"2026-11-02");var second=representative("G2B_REGISTERED",51,"2026-10-01");
        assertFalse(select(List.of(first,second)).usable());assertFalse(select(List.of(second,first)).usable());
        var scoped=new ProfileItem(second.itemId(),second.field(),Map.of("branchKey","x"),second.value(),second.sourceType(),second.effectiveDate(),second.verificationStatus(),second.evidenceIds());
        assertFalse(select(List.of(scoped)).usable());
    }
    @Test void missingCountKeepsProjectionWithoutRecommendationGate() {
        var projection=new AssessmentCompanyProjector().project(input(List.of()));
        assertFalse(projection.personnel().usable());assertNull(projection.personnel().count());assertNotNull(projection.sha256());
        assertTrue(projection.json().contains("NONE"));
    }
    @Test void sameFrozenProjectionIsReproducibleAndDoesNotUseWallClock() {
        var input=input(List.of(representative("SELF_REPORTED",65,"2026-10-01")));var projector=new AssessmentCompanyProjector();
        assertEquals(projector.project(input).sha256(),projector.project(input).sha256());
    }
    @Test void projectionStillPreservesLegacyPatentCandidatesWithoutPromotingThem() {
        var candidate=new ProfileItem(UUID.randomUUID(),"patentCandidates",List.of(Map.of("title","search patent")),"KIPRIS_PATENT",null,"CANDIDATE",List.of());
        var projected=new AssessmentCompanyProjector().project(input(List.of(representative("NPS_SUBSCRIBER",51,"2026-10-01"),candidate)));
        assertTrue(projected.json().contains("NPS_SUBSCRIBER"));assertTrue(projected.json().contains("CANDIDATE"));
        assertFalse(projected.json().contains("employeeCount"));assertEquals(51L,projected.personnel().count());
    }
}
