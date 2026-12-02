package a509.sai42.analysis.llm.application;
import java.util.*;
import org.junit.jupiter.api.Test;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static a509.sai42.analysis.llm.api.EvidenceCandidateSelector.*;
import static org.junit.jupiter.api.Assertions.*;
class RuleBasedEvidenceSelectorTest {
    RuleBasedEvidenceSelector selector=new RuleBasedEvidenceSelector();
    List<AllowedEvidence> company=evidence().stream().filter(e->e.ref().domain()==EvidenceDomain.COMPANY).toList();
    @Test void lexicalOverlapRanksFirstAndBudgetCutIsRecordedAsOmission() {
        var selection=selector.select(new SelectionRequest(List.of(new Query("q","문서 검색 시스템 구축")),company,1,20));
        assertEquals(List.of(company("c1","공공기관 문서 검색 시스템 구축 및 유지보수 수행 실적").ref()),selection.selectedByQuery().get("q"));
        assertEquals(1,selection.coverage().size()); assertEquals(CoverageNote.Kind.OMITTED,selection.coverage().getFirst().kind());
        assertEquals(2,selection.coverage().getFirst().count()); assertEquals(RuleBasedEvidenceSelector.VERSION,selection.selectorVersion());
    }
    @Test void outputIsDeterministicAcrossCandidateOrderAndUnionKeepsPerQueryMapping() {
        var reversed=new ArrayList<>(company); Collections.reverse(reversed);
        var queries=List.of(new Query("a","클라우드 데이터 분석"),new Query("b","ISO 27001 정보보호"));
        var one=selector.select(new SelectionRequest(queries,company,1,20)); var two=selector.select(new SelectionRequest(queries,reversed,1,20));
        assertEquals(one.selectedByQuery(),two.selectedByQuery()); assertEquals(2,one.selected().size());
        assertNotEquals(one.selectedByQuery().get("a"),one.selectedByQuery().get("b"));
    }
    @Test void tooManyQueriesIsABudgetFailureNotASilentCut() {
        var failure=assertThrows(AssessmentFailure.class,()->selector.select(new SelectionRequest(List.of(new Query("a","x y"),new Query("b","x y")),company,5,1)));
        assertEquals(AssessmentFailure.Kind.BUDGET,failure.kind()); assertEquals(AssessmentFailure.Stage.EVIDENCE_SELECTION,failure.stage());
    }
    @Test void noCandidatesIsReportedAsUnprocessedNotAsCompleteSurvey() {
        var selection=selector.select(new SelectionRequest(List.of(new Query("q","검색")),List.of(),5,5));
        assertTrue(selection.selected().isEmpty()); assertEquals(CoverageNote.Kind.UNPROCESSED,selection.coverage().getFirst().kind());
    }
}
