package a509.sai42.analysis.llm.application;

import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.DocumentExtractionResponse.*;
import static a509.sai42.analysis.llm.api.ExtractionReview.*;
import static org.junit.jupiter.api.Assertions.*;

class ExtractionReviewPolicyTest {
    record LegacyResponse(UUID requestId,String documentManifestHash,List<DocumentRead> documents,
        List<Candidate> candidates,List<String> extractionCoverage,List<String> unresolved) {}
    UUID doc=UUID.fromString("00000000-0000-0000-0000-000000000001");
    Citation citation=new Citation(doc,9,"평가 방법","평가위원 전원의 산술 평균");
    DocumentExtractionResponse response(ExtractionReview review,List<String> legacy) {
        return new DocumentExtractionResponse(UUID.fromString("00000000-0000-0000-0000-000000000002"),"a".repeat(64),
            List.of(new DocumentRead(doc,ReadStatus.COMPLETE,null)),List.of(
                new Candidate("crit-1",null,Kind.OFFICIAL_QUALITATIVE,"기술","평균 산식",java.math.BigDecimal.TEN,"점","평균",List.of(citation)),
                new Candidate("elig-1",null,Kind.ELIGIBILITY,"보증금","5%",null,null,null,List.of(citation)),
                new Candidate("task-1",null,Kind.TASK,"구축","검색 구축",null,null,null,List.of(citation))),List.of(),legacy,review);
    }
    Issue issue(String id,Scope scope,String candidate) {
        return new Issue(id,Reason.SOURCE_CONFLICT,scope,List.of(candidate),"문서 간 기준이 다름",List.of(citation));
    }
    @Test void normalProcessingNotesDoNotHoldAnyStageAndAreRetained() {
        var notes=Arrays.stream(NoteCode.values()).filter(c->c!=NoteCode.MISSING_OPTIONAL_UNIT_PRESERVED).map(code->new ProcessingNote(code,"원문 보존 처리 설명",List.of(citation))).toList();
        var response=response(new ExtractionReview(List.of(),notes),List.of());
        var decision=new ExtractionReviewPolicy().assess(response);
        assertTrue(decision.heldScopes().isEmpty());
        assertEquals(4,response.review().processingNotes().size());
        assertTrue(CanonicalHashing.canonicalJson(response).contains("PARENT_POINTS_NOT_DOUBLE_COUNTED"));
    }
    @Test void actualScoringAndBondConflictsDoNotBecomeTaskFailureOrZeroScore() {
        var response=response(new ExtractionReview(List.of(issue("average",Scope.OFFICIAL_SCORING,"crit-1"),
            issue("bond",Scope.ELIGIBILITY,"elig-1")),List.of()),List.of());
        var decision=new ExtractionReviewPolicy().assess(response);
        assertFalse(decision.allows(Scope.OFFICIAL_SCORING));assertFalse(decision.allows(Scope.ELIGIBILITY));
        assertTrue(decision.allows(Scope.TASK_FIT));assertTrue(decision.allows(Scope.WHOLE_INPUT));
        assertEquals(Set.of("crit-1"),decision.heldCandidates().get(Scope.OFFICIAL_SCORING));
        assertEquals(java.math.BigDecimal.TEN,response.candidates().getFirst().maxScore());
    }
    @Test void legacyTextCannotBeClearedByAddingAnInformationalNote() {
        var response=response(new ExtractionReview(List.of(),List.of(new ProcessingNote(NoteCode.NO_BONUS_FOUND,"정상",List.of(citation)))),List.of("충돌인지 안내인지 미분류"));
        var decision=new ExtractionReviewPolicy().assess(response);
        for(var scope:Scope.values())assertFalse(decision.allows(scope));
    }
    @Test void parentConflictAlsoHoldsItsDescendantsButNotOtherCandidates() {
        var original=response(null,List.of());var candidates=new ArrayList<>(original.candidates());
        candidates.add(new Candidate("child","crit-1",Kind.OFFICIAL_QUALITATIVE,"하위 기준","상세",java.math.BigDecimal.ONE,"점","비율",List.of(citation)));
        var response=new DocumentExtractionResponse(original.requestId(),original.documentManifestHash(),original.documents(),candidates,List.of(),List.of(),
            new ExtractionReview(List.of(issue("average",Scope.OFFICIAL_SCORING,"crit-1")),List.of()));
        var decision=new ExtractionReviewPolicy().assess(response);
        assertFalse(decision.allowsCandidate(Scope.OFFICIAL_SCORING,"child"));
        assertTrue(decision.allowsCandidate(Scope.ELIGIBILITY,"elig-1"));assertTrue(decision.allowsCandidate(Scope.TASK_FIT,"task-1"));
    }
    @Test void missingOptionalUnitNoteNeedsTheMatchingNumericSourceAndCannotClearLegacyReview() {
        var original=response(null,List.of());var c=original.candidates().getFirst();var candidates=new ArrayList<>(original.candidates());
        candidates.set(0,new Candidate(c.candidateId(),c.parentId(),c.kind(),c.title(),c.detail(),c.maxScore(),null,c.method(),c.citations()));
        var note=new ProcessingNote(NoteCode.MISSING_OPTIONAL_UNIT_PRESERVED,"단위는 원문에 없어 null 유지",List.of(citation));
        var metadata=new ExtractionReview(List.of(),List.of(note));
        assertThrows(AssessmentFailure.class,()->new ExtractionReviewPolicy().assess(response(metadata,List.of())));
        var response=new DocumentExtractionResponse(original.requestId(),original.documentManifestHash(),original.documents(),candidates,List.of(),List.of(),metadata);
        assertTrue(new ExtractionReviewPolicy().assess(response).heldScopes().isEmpty());
        var legacy=new DocumentExtractionResponse(response.requestId(),response.documentManifestHash(),response.documents(),response.candidates(),List.of(),List.of("미분류 검토"),metadata);
        assertFalse(new ExtractionReviewPolicy().assess(legacy).allows(Scope.TASK_FIT));
    }
    @Test void optionalUnitNoteAcceptsDifferentLocationTextOnlyForTheSameSourceAnchor() {
        var original=response(null,List.of());var first=original.candidates().getFirst();var candidates=new ArrayList<>(original.candidates());
        candidates.set(0,new Candidate(first.candidateId(),first.parentId(),first.kind(),first.title(),first.detail(),first.maxScore(),null,first.method(),first.citations()));
        for(var anchor:List.of(new Citation(doc,citation.page(),"다른 절 제목",citation.quote()),
            new Citation(UUID.randomUUID(),citation.page(),"다른 절 제목",citation.quote()),
            new Citation(doc,citation.page()+1,"다른 절 제목",citation.quote()),new Citation(doc,citation.page(),"다른 절 제목","다른 원문"))) {
            var note=new ProcessingNote(NoteCode.MISSING_OPTIONAL_UNIT_PRESERVED,"원문에 단위 미기재",List.of(anchor));
            var metadata=new ExtractionReview(List.of(issue("average",Scope.OFFICIAL_SCORING,"crit-1")),List.of(note));
            var replay=new DocumentExtractionResponse(original.requestId(),original.documentManifestHash(),original.documents(),candidates,List.of(),List.of(),metadata);
            if(anchor.documentId().equals(doc)&&anchor.page()==citation.page()&&anchor.quote().equals(citation.quote())) {
                var decision=new ExtractionReviewPolicy().assess(replay);
                assertFalse(decision.allows(Scope.OFFICIAL_SCORING));assertTrue(decision.allows(Scope.TASK_FIT));
                assertEquals(note,replay.review().processingNotes().getFirst());assertNull(replay.candidates().getFirst().unit());
            } else assertThrows(AssessmentFailure.class,()->new ExtractionReviewPolicy().assess(replay));
        }
    }
    @Test void unknownCandidateWrongScopeMissingEvidenceAndDuplicateIssueReject() {
        for(var issues:List.of(List.of(issue("a",Scope.TASK_FIT,"crit-1")),List.of(issue("a",Scope.OFFICIAL_SCORING,"foreign")),
            List.of(issue("a",Scope.OFFICIAL_SCORING,"crit-1"),issue("a",Scope.OFFICIAL_SCORING,"crit-1")),
            List.of(new Issue("a",Reason.SOURCE_CONFLICT,Scope.OFFICIAL_SCORING,List.of("crit-1"),"충돌",List.of()))))
            assertThrows(AssessmentFailure.class,()->new ExtractionReviewPolicy().assess(response(new ExtractionReview(issues,List.of()),List.of())));
    }
    @Test void legacyCanonicalShapeAndRoundTripChecksumRemainUnchanged() {
        var response=response(null,List.of("기존 검토"));
        var legacy=new LegacyResponse(response.requestId(),response.documentManifestHash(),response.documents(),response.candidates(),response.extractionCoverage(),response.unresolved());
        assertEquals(CanonicalHashing.canonicalJson(legacy),CanonicalHashing.canonicalJson(response));
        assertEquals(CanonicalHashing.sha256(legacy),response.checksum());
        var mapper=new JsonMapper();assertEquals(response.checksum(),mapper.readValue(mapper.writeValueAsString(response),DocumentExtractionResponse.class).checksum());
        var scoped=response(new ExtractionReview(List.of(issue("a",Scope.OFFICIAL_SCORING,"crit-1")),List.of()),List.of());
        assertEquals(scoped,mapper.readValue(mapper.writeValueAsString(scoped),DocumentExtractionResponse.class));
        assertNotEquals(response.checksum(),scoped.checksum());
    }
}
