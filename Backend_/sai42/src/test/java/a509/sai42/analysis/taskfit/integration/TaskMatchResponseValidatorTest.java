package a509.sai42.analysis.taskfit.integration;
import java.util.*;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static a509.sai42.analysis.taskfit.integration.TaskMatchClient.*;
import static a509.sai42.analysis.taskfit.TaskRelevance.Relevance.*;
class TaskMatchResponseValidatorTest {
    UUID task=UUID.randomUUID(),noticeEvidence=UUID.randomUUID(),companyEvidence=UUID.randomUUID(),project=UUID.randomUUID();
    TaskMatchResponseValidator validator=new TaskMatchResponseValidator();
    Request request(boolean complete) { return new Request(UUID.randomUUID(),a509.sai42.common.domain.DataBasis.COMPANY_SHARED,
        UUID.randomUUID(),1,UUID.randomUUID(),List.of(new Task(task,"real task",Set.of(noticeEvidence))),
        List.of(new Project(project,"project","confirmed source text","G2B_AWARD",Set.of(companyEvidence))),complete); }
    Match match(Set<UUID> ids) { return new Match(task,true,DIRECT,null,Set.of(noticeEvidence),ids,Set.of(project)); }
    @Test void forgedEvidenceBecomesNonComparableRatherThanZero() {
        var result=validator.validate(request(true),new Response(List.of(match(Set.of(UUID.randomUUID()))),"m","p"),Map.of(task,BigDecimal.ONE)).getFirst();
        assertFalse(result.comparable());assertNull(result.relevance());assertEquals("EVIDENCE_NOT_ALLOWED",result.nonComparableReason());
    }
    @Test void newTaskMatchingRejectsEvidenceOutsideAnyAllowedSet() {
        var weights = Map.of(task, BigDecimal.ONE);
        var invalid = List.of(
            match(Set.of(UUID.randomUUID())),
            new Match(task,true,DIRECT,null,Set.of(UUID.randomUUID()),Set.of(companyEvidence),Set.of(project)),
            new Match(task,true,DIRECT,null,Set.of(noticeEvidence),Set.of(companyEvidence),Set.of(UUID.randomUUID())));
        for (var item : invalid) {
            var failure = assertThrows(IllegalArgumentException.class, () -> validator.validateForTaskMatching(
                request(true), new Response(List.of(item), "m", "p"), weights));
            assertEquals("EVIDENCE_NOT_ALLOWED", failure.getMessage());
        }
    }

    @Test void strictMatchingPreservesNormalOutcomesButDoesNotAdoptAnExtractionFailure() {
        var weights = Map.of(task, BigDecimal.ONE);
        var noEvidence = new Match(task,true,NO_EVIDENCE,null,Set.of(),Set.of(),Set.of());
        var notComparable = new Match(task,false,null,"COMPANY_INFORMATION_INSUFFICIENT",Set.of(),Set.of(),Set.of());
        var extractionFailed = new Match(task,false,null,"EXTRACTION_FAILED",Set.of(),Set.of(),Set.of());
        assertEquals(NO_EVIDENCE, validator.validateForTaskMatching(request(true),
            new Response(List.of(noEvidence), "m", "p"), weights).getFirst().relevance());
        assertFalse(validator.validateForTaskMatching(request(true),
            new Response(List.of(notComparable), "m", "p"), weights).getFirst().comparable());
        assertThrows(IllegalArgumentException.class, () -> validator.validateForTaskMatching(request(false),
            new Response(List.of(noEvidence), "m", "p"), weights));
        assertThrows(IllegalArgumentException.class, () -> validator.validateForTaskMatching(request(true),
            new Response(List.of(extractionFailed), "m", "p"), weights));
    }

    @Test void missingDuplicateAndUnexpectedTaskIdsAreChecked() {
        var valid=match(Set.of(companyEvidence));
        assertThrows(IllegalArgumentException.class,()->validator.validate(request(true),new Response(List.of(valid,valid),"m","p"),Map.of(task,BigDecimal.ONE)));
        assertThrows(IllegalArgumentException.class,()->validator.validate(request(true),new Response(List.of(),"m","p"),Map.of(task,BigDecimal.ONE)));
        assertThrows(IllegalArgumentException.class,()->validator.validate(request(true),new Response(List.of(new Match(UUID.randomUUID(),true,NO_EVIDENCE,null,Set.of(),Set.of(),Set.of())),"m","p"),Map.of(task,BigDecimal.ONE)));
    }
    @Test void noEvidenceRequiresCompletedComparisonNotMerelyEmptyRecords() {
        var none=new Response(List.of(new Match(task,true,NO_EVIDENCE,null,Set.of(),Set.of(),Set.of())),"m","p");
        assertFalse(validator.validate(request(false),none,Map.of(task,BigDecimal.ONE)).getFirst().comparable());
        assertEquals(NO_EVIDENCE,validator.validate(request(true),none,Map.of(task,BigDecimal.ONE)).getFirst().relevance());
    }
    @Test void validEvidenceSurvivesAndMissingWeightDoesNotBecomeEqualWeight() {
        var response=new Response(List.of(match(Set.of(companyEvidence))),"m","p");
        assertTrue(validator.validate(request(true),response,Map.of(task,BigDecimal.ONE)).getFirst().comparable());
        assertThrows(IllegalArgumentException.class,()->validator.validate(request(true),response,Map.of()));
    }
    @Test void onlyNormallyJudgedSelectedS3TasksProduceResults() {
        var selected=request(true);UUID excludedCandidate=UUID.randomUUID();
        assertThrows(IllegalArgumentException.class,()->validator.validate(selected,new Response(List.of(),"m","p"),Map.of(task,BigDecimal.ONE)));
        var result=validator.validate(selected,new Response(List.of(new Match(task,false,null,"COMPANY_INFORMATION_INSUFFICIENT",Set.of(),Set.of(),Set.of())),"m","p"),Map.of(task,BigDecimal.ONE));
        assertEquals(List.of(task),result.stream().map(a509.sai42.analysis.taskfit.TaskRelevance::taskId).toList());
        assertFalse(result.getFirst().comparable());
        assertThrows(IllegalArgumentException.class,()->validator.validate(selected,
            new Response(List.of(new Match(excludedCandidate,true,NO_EVIDENCE,null,Set.of(),Set.of(),Set.of())),"m","p"),Map.of(task,BigDecimal.ONE)));
    }
}
