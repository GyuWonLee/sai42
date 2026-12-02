package a509.sai42.analysis.eligibility;
import java.util.*;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static a509.sai42.analysis.eligibility.JudgmentStatus.*;
import static a509.sai42.analysis.eligibility.EligibilityComposer.*;
class EligibilityComposerTest {
    EligibilityComposer composer=new EligibilityComposer();
    Node leaf(JudgmentStatus status) { return new Node(UUID.randomUUID(),true,false,null,status,List.of()); }
    Node notApplicableLeaf() { return new Node(UUID.randomUUID(),true,true,null,null,List.of()); }
    Node group(Operator op,Node... children) { return new Node(UUID.randomUUID(),true,false,op,null,List.of(children)); }
    @Test void exhaustiveAndOrPriority() {
        var and=List.of(PARTICIPATION_RESTRICTED,SOURCE_REVIEW_REQUIRED,COMPANY_INFO_REQUIRED,ACTION_REQUIRED,SATISFIED);
        var or=List.of(SATISFIED,ACTION_REQUIRED,SOURCE_REVIEW_REQUIRED,COMPANY_INFO_REQUIRED,PARTICIPATION_RESTRICTED);
        for(var a:JudgmentStatus.values()) for(var b:JudgmentStatus.values()) {
            assertEquals(and.get(Math.min(and.indexOf(a),and.indexOf(b))),composer.combine(Operator.AND,List.of(a,b)));
            assertEquals(or.get(Math.min(or.indexOf(a),or.indexOf(b))),composer.combine(Operator.OR,List.of(a,b)));
        }
    }
    @Test void satisfiedOrDoesNotRaiseFlagsForUnconfirmedAlternative() {
        var result=composer.compose(List.of(group(Operator.OR,leaf(SATISFIED),leaf(COMPANY_INFO_REQUIRED),leaf(SOURCE_REVIEW_REQUIRED))));
        assertEquals(SATISFIED,result.summary());assertFalse(result.needsCompanyInput());assertFalse(result.needsSourceReview());
        assertEquals(new BigDecimal("1.0000"),result.confirmationRatio()); assertEquals(1,result.applicableGroupCount());
    }
    @Test void zeroApplicableGroupsStayUnderSourceReviewUntilProofContractExists() {
        // Same as sp_finalize_analysis: no caller-supplied boolean can turn zero groups into SATISFIED (contract 6.2).
        for(var groups:List.of(List.<Node>of(),List.of(notApplicableLeaf()))) {
            var result=composer.compose(groups);
            assertEquals(SOURCE_REVIEW_REQUIRED,result.summary()); assertNull(result.confirmationRatio());
            assertTrue(result.needsSourceReview()); assertFalse(result.needsCompanyInput()); assertEquals(0,result.applicableGroupCount());
        }
    }
    @Test void notApplicableHasNullJudgmentAndDoesNotAffectDenominator() {
        var na=notApplicableLeaf();
        var result=composer.compose(List.of(na,leaf(SATISFIED),leaf(COMPANY_INFO_REQUIRED),leaf(ACTION_REQUIRED)));
        assertNull(result.judgments().get(na.id())); assertEquals(new BigDecimal("0.3333"),result.confirmationRatio());
        assertTrue(result.needsCompanyInput()); assertEquals(COMPANY_INFO_REQUIRED,result.summary());
        assertThrows(UnsupportedOperationException.class,()->result.judgments().clear());
    }
    @Test void applicableGroupWithoutApplicableChildIsRejectedLikeSql() {
        // fn_be3_rule_judgment raises 23514; the adapter must mark such a group not applicable instead.
        for(var op:Operator.values())
            assertThrows(IllegalArgumentException.class,()->composer.compose(List.of(group(op,notApplicableLeaf()))));
        var naGroup=new Node(UUID.randomUUID(),true,true,Operator.AND,null,List.of(notApplicableLeaf()));
        var result=composer.compose(List.of(naGroup,leaf(SATISFIED)));
        assertNull(result.judgments().get(naGroup.id())); assertEquals(SATISFIED,result.summary());
        assertThrows(IllegalArgumentException.class,()->composer.combine(Operator.AND,List.of()));
    }
    @Test void notAndUnknownDoNotInventBooleanNegation() {
        for(var op:List.of(Operator.NOT,Operator.UNKNOWN)) assertEquals(SOURCE_REVIEW_REQUIRED,
            composer.compose(List.of(group(op,leaf(SATISFIED)))).summary());
    }
    @Test void duplicateIdentityIsNotSilentlyMerged() {
        var one=leaf(SATISFIED); assertThrows(IllegalArgumentException.class,()->composer.compose(List.of(one,one)));
    }
    @Test void missingFilterFactIsNeitherPassedNorExcluded() {
        var judge=new FilterResultJudge(); assertEquals(FilterResultJudge.Status.UNDETERMINED,judge.judge(new FilterResultJudge.Fact("REGION_MATCH",true,null)));
        assertEquals(FilterResultJudge.Status.EXCLUDED,judge.judge(new FilterResultJudge.Fact("REGION_MATCH",true,true)));
        assertEquals(FilterResultJudge.Status.NOT_APPLICABLE,judge.judge(new FilterResultJudge.Fact("REGION_MATCH",false,null)));
    }
}
