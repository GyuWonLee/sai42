package a509.sai42.analysis.worker;

import java.util.*;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import a509.sai42.analysis.input.CompanyAnalysisInputAssembler;
import a509.sai42.analysis.eligibility.StructuredEligibilityService;
import a509.sai42.analysis.llm.application.NoticeExtractionApproval;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import static a509.sai42.analysis.llm.AdoptedNoticeFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OperationalAdoptedAssemblerTest {
    @Test void serverAdoptedHierarchyLogicPointsAndTaskDetailsSurviveMethodSupplementation(){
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
        var manifest=new ThreeStageAssessmentManifest(new AssessmentExecutionManifest.ProviderStage("GMS","test-model","notice-methods-v1","c".repeat(64),"notice-methods-response-v1"),
            a509.sai42.analysis.llm.AssessmentFixtures.manifest(),a509.sai42.analysis.input.PersonnelCountSelector.VERSION);
        var assembler=new OperationalApprovedAssembler(jdbc,company,structured,(c,p,r)->manifest,c->List.of());
        var result=assembler.assembleAdopted(scope,prepared(),Map.of(LEAF,"QUALITATIVE"),"d".repeat(64));
        var input=result.fixedInput();
        assertTrue(result.candidateIds().isEmpty());assertTrue(result.citationSpans().isEmpty());
        assertEquals(List.of(PARENT,LEAF,PRICE),input.officialCriteria().stream().map(c->c.criterionId()).toList());
        assertEquals(PARENT,input.officialCriteria().get(1).parentId());assertEquals(fixed().criteria().get(1).officialPoints(),input.officialCriteria().get(1).maxScore());
        assertEquals("PRICE",input.officialCriteria().get(2).method());assertNull(input.officialCriteria().getFirst().method());
        assertEquals(Set.of(LEAF,PRICE),result.scoringPolicy().criteria().keySet());result.scoringPolicy().validate(input.officialCriteria());
        assertEquals("OR",input.eligibilityRules().getFirst().logicalOperator());assertEquals(fixed().eligibilityRules().getFirst().requirement(),input.eligibilityRules().getFirst().requirement());
        assertEquals(fixed().tasks().getFirst().technology(),input.tasks().getFirst().technology());assertEquals(fixed().tasks().getFirst().deliverables(),input.tasks().getFirst().deliverables());
        assertEquals(Set.copyOf(prepared().refs(TASK)),Set.copyOf(input.tasks().getFirst().noticeEvidence()));
        assertTrue(input.allowedEvidence().stream().anyMatch(e->e.text().equals(QUALITY.quote())));
        // 날짜가 없는 채택 공고도 정형 판정에 전달한다. 날짜 의존 판정의 보류는 서비스가 담당한다.
        verify(structured).assess(VERSION,profile,null);
    }
    @Test void incompleteOrForeignMethodsStopBeforeCompanyOrDatabaseReads(){var jdbc=mock(NamedParameterJdbcTemplate.class);var company=mock(CompanyAnalysisInputAssembler.class);
        var assembler=new OperationalApprovedAssembler(jdbc,company,mock(StructuredEligibilityService.class),(c,p,r)->null,c->List.of());
        var scope=new NoticeExtractionApproval.FixedScope(UUID.randomUUID(),UUID.randomUUID(),DataBasis.PUBLIC_ONLY,UUID.randomUUID(),VERSION,BUNDLE,1);
        assertThrows(AssessmentFailure.class,()->assembler.assembleAdopted(scope,prepared(),Map.of(),"d".repeat(64)));
        assertThrows(AssessmentFailure.class,()->assembler.assembleAdopted(scope,prepared(),Map.of(LEAF,"PRICE"),"d".repeat(64)));
        verifyNoInteractions(jdbc,company);
    }
}
