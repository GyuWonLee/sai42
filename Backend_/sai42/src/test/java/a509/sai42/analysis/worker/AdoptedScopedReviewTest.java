package a509.sai42.analysis.worker;

import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import a509.sai42.analysis.input.CompanyAnalysisInputAssembler;
import a509.sai42.analysis.eligibility.*;
import a509.sai42.analysis.llm.application.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse.*;
import a509.sai42.analysis.llm.api.ExtractionReview.*;
import a509.sai42.analysis.llm.api.NoticeMethodEnrichment.*;
import a509.sai42.analysis.llm.api.DocumentExtractionResponse.Citation;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import static a509.sai42.analysis.llm.AdoptedNoticeFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** notice-methods-v2: adopted entity ids name source conflicts; the server only reduces certainty. */
class AdoptedScopedReviewTest {
    static Issue issue(Scope scope,UUID... ids){
        return new Issue("i1",Reason.SOURCE_CONFLICT,scope,Arrays.stream(ids).map(UUID::toString).toList(),"문서 간 기준이 다르다",
            List.of(new Citation(DOC,3,"표 1","기준 A"),new Citation(DOC,4,"표 2","기준 B")));
    }
    static ScopedResponse scoped(Input in,List<DocumentRead> docs,List<String> unresolved,List<Issue> issues,List<ProcessingNote> notes){
        var methods=response(in).methods();
        return new ScopedResponse(in.documents().requestId(),in.checksum(),in.documents().documentManifestHash(),in.adopted().checksum(),docs,unresolved,methods,new ExtractionReview(issues,notes));
    }
    static List<DocumentRead> complete(){return List.of(new DocumentRead(DOC,ReadStatus.COMPLETE,""));}

    @Test void validResponseKeepsMethodsAndReviewWithoutDecidingHolds(){
        var in=input();var validated=scoped(in,complete(),List.of(),List.of(issue(Scope.ELIGIBILITY,RULE)),List.of()).validate(in);
        assertEquals(Map.of(LEAF,"QUALITATIVE"),validated.methods());assertTrue(validated.documentsComplete());assertEquals(1,validated.review().issues().size());
        var partial=scoped(in,List.of(new DocumentRead(DOC,ReadStatus.PARTIAL,"5쪽 판독 불가")),List.of(),List.of(),List.of()).validate(in);
        assertFalse(partial.documentsComplete());
        assertFalse(scoped(in,complete(),List.of("표 일부 미판독"),List.of(),List.of()).validate(in).documentsComplete());
    }
    @Test void inventedIdsForeignDocumentsNotesOrMissingManifestEntriesAreRejected(){
        var in=input();
        assertThrows(AssessmentFailure.class,()->scoped(in,complete(),List.of(),List.of(issue(Scope.ELIGIBILITY,UUID.randomUUID())),List.of()).validate(in));
        var foreign=new Issue("i1",Reason.SOURCE_CONFLICT,Scope.ELIGIBILITY,List.of(RULE.toString()),"다름",List.of(new Citation(UUID.randomUUID(),1,"표","기준")));
        assertThrows(AssessmentFailure.class,()->scoped(in,complete(),List.of(),List.of(foreign),List.of()).validate(in));
        var longQuote=new Issue("i1",Reason.SOURCE_CONFLICT,Scope.ELIGIBILITY,List.of(RULE.toString()),"다름",List.of(new Citation(DOC,1,"표","가".repeat(501))));
        assertThrows(AssessmentFailure.class,()->scoped(in,complete(),List.of(),List.of(longQuote),List.of()).validate(in));
        var blankLocation=new Issue("i1",Reason.SOURCE_CONFLICT,Scope.ELIGIBILITY,List.of(RULE.toString()),"다름",List.of(new Citation(DOC,1," ","기준")));
        assertThrows(AssessmentFailure.class,()->scoped(in,complete(),List.of(),List.of(blankLocation),List.of()).validate(in));
        assertThrows(AssessmentFailure.class,()->scoped(in,List.of(),List.of(),List.of(),List.of()).validate(in));
        assertThrows(AssessmentFailure.class,()->scoped(in,List.of(new DocumentRead(DOC,ReadStatus.PARTIAL,"")),List.of(),List.of(),List.of()).validate(in));
        var note=new ProcessingNote(NoteCode.NO_BONUS_FOUND,"가산 없음",List.of(new Citation(DOC,1,"표","가산")));
        assertThrows(AssessmentFailure.class,()->scoped(in,complete(),List.of(),List.of(),List.of(note)).validate(in));
        var duplicate=issue(Scope.ELIGIBILITY,RULE);
        assertThrows(AssessmentFailure.class,()->scoped(in,complete(),List.of(),List.of(duplicate,duplicate),List.of()).validate(in));
    }
    @Test void eligibilityConflictHoldsOnlyTheLeafAndDefersEveryOfficialCriterion(){
        var accepted=assemble();var input=accepted.fixedInput();
        var projected=ScopedSourceReview.projectAdopted(input,accepted,new ExtractionReview(List.of(issue(Scope.ELIGIBILITY,RULE)),List.of()));
        assertEquals(JudgmentStatus.SOURCE_REVIEW_REQUIRED,projected.judgments().get(RULE));
        assertEquals(Set.of(PARENT,LEAF,PRICE),ScopedSourceReview.heldCriteria(projected.input()));
        assertTrue(ScopedSourceReview.permitsPartialTaskResult(projected.input(),accepted.extractionChecksum()));
        assertFalse(ScopedSourceReview.permitsPartialTaskResult(projected.input(),"0".repeat(64)));
        // The adopted facts are unchanged; only the server projection carries the review.
        assertEquals(input.eligibilityRules(),projected.input().eligibilityRules());assertEquals(input.officialCriteria(),projected.input().officialCriteria());
        assertEquals(input.tasks(),projected.input().tasks());
    }
    @Test void scoringConflictKeepsServerEligibilityAndDefersOfficialScores(){
        var accepted=assemble();
        var projected=ScopedSourceReview.projectAdopted(accepted.fixedInput(),accepted,new ExtractionReview(List.of(issue(Scope.OFFICIAL_SCORING,LEAF)),List.of()));
        // Scoring conflicts never touch eligibility: the server judgment and summary stay exactly as assembled.
        assertEquals(accepted.judgments(),projected.judgments());assertEquals(accepted.eligibilitySummary(),projected.summary());
        assertEquals(Set.of(),Set.copyOf(ScopedSourceReview.constraints(projected.input()).rules()));
        assertEquals(Set.of(PARENT,LEAF,PRICE),ScopedSourceReview.heldCriteria(projected.input()));
    }
    @Test void wholeTaskOrMismatchedScopesKeepTheWholeAnalysisOnHold(){
        var accepted=assemble();var input=accepted.fixedInput();
        for(var review:List.of(issue(Scope.WHOLE_INPUT,RULE),issue(Scope.TASK_FIT,TASK))){
            var failure=assertThrows(AssessmentFailure.class,()->ScopedSourceReview.projectAdopted(input,accepted,new ExtractionReview(List.of(review),List.of())));
            assertEquals(AssessmentFailure.Kind.PLAN_NOT_READY,failure.kind());assertTrue(failure.getMessage().startsWith("SCOPED_REVIEW_WHOLE_HOLD"));
        }
        for(var review:List.of(issue(Scope.ELIGIBILITY,LEAF),issue(Scope.OFFICIAL_SCORING,RULE))){
            var failure=assertThrows(AssessmentFailure.class,()->ScopedSourceReview.projectAdopted(input,accepted,new ExtractionReview(List.of(review),List.of())));
            assertEquals(AssessmentFailure.Kind.PLAN_NOT_READY,failure.kind());assertTrue(failure.getMessage().startsWith("SCOPED_REVIEW_TARGET_MISMATCH"));
        }
        assertThrows(AssessmentFailure.class,()->ScopedSourceReview.projectAdopted(input,accepted,new ExtractionReview(List.of(),List.of())));
    }
    @Test void versionHelpersKeepV1Distinct(){
        assertTrue(NoticeMethodEnrichment.adopted("notice-methods-v1"));assertTrue(NoticeMethodEnrichment.adopted("notice-methods-v2"));assertTrue(NoticeMethodEnrichment.adopted("notice-methods-v3"));assertTrue(NoticeMethodEnrichment.scoped("notice-methods-v3"));assertEquals("notice-methods-response-v2-scoped",NoticeMethodEnrichment.schema("notice-methods-v3"));
        assertFalse(NoticeMethodEnrichment.adopted("extraction-v6"));assertFalse(NoticeMethodEnrichment.scoped("notice-methods-v1"));
        assertEquals("notice-methods-response-v1",NoticeMethodEnrichment.schema("notice-methods-v1"));
        assertEquals("notice-methods-response-v2-scoped",NoticeMethodEnrichment.schema("notice-methods-v2"));assertNull(NoticeMethodEnrichment.schema("extraction-v6"));
    }

    static NoticeExtractionApproval.Approved assemble(){
        UUID analysis=UUID.randomUUID(),companyId=UUID.randomUUID(),profileId=UUID.randomUUID();
        var scope=new NoticeExtractionApproval.FixedScope(analysis,companyId,DataBasis.COMPANY_SHARED,profileId,VERSION,BUNDLE,1);
        var jdbc=mock(NamedParameterJdbcTemplate.class);var company=mock(CompanyAnalysisInputAssembler.class);var structured=mock(StructuredEligibilityService.class);
        var row=new HashMap<String,Object>();row.put("input_hash","a".repeat(64));row.put("context","{}");row.put("profile",profileId);row.put("basis","COMPANY_SHARED");row.put("company",companyId);
        row.put("profile_version",3L);row.put("profile_hash","b".repeat(64));row.put("notice_version_no",2L);row.put("notice_input_hash","notice-input");row.put("structure_version","notice/v1");row.put("canonical_hash","canonical");
        row.put("execution","{\"criteriaCatalogVersion\":\"criteria-catalog-v1\",\"classificationPolicyVersion\":\"classification-policy-v1\",\"rubricVersion\":\"assessment-rubric-v1\",\"classificationRequestId\":\""+UUID.randomUUID()+"\"}");
        when(jdbc.queryForList(anyString(),any(SqlParameterSource.class))).thenReturn(List.of(row));
        var profile=new CompanyProfileSnapshot(companyId,scope.dataBasis(),profileId,3,"b".repeat(64),Instant.EPOCH,List.of(),List.of());
        var performance=new PerformanceSnapshot(companyId,scope.dataBasis(),profileId,3,Instant.EPOCH,List.of(),List.of());
        when(company.assemble(companyId,scope.dataBasis(),profileId,3)).thenReturn(new CompanyAnalysisInputAssembler.Input(profile,performance,Set.of()));
        var manifest=new ThreeStageAssessmentManifest(new AssessmentExecutionManifest.ProviderStage("GMS","test-model","notice-methods-v2","c".repeat(64),"notice-methods-response-v2-scoped"),
            a509.sai42.analysis.llm.AssessmentFixtures.manifest(),a509.sai42.analysis.input.PersonnelCountSelector.VERSION);
        var assembler=new OperationalApprovedAssembler(jdbc,company,structured,(c,p,r)->manifest,c->List.of());
        return assembler.assembleAdopted(scope,prepared(),Map.of(LEAF,"QUALITATIVE"),"d".repeat(64));
    }
}
