package a509.sai42.conversation;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.analysis.api.*;
import a509.sai42.company.api.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.notice.basic.NoticeChatQueryService;
import tools.jackson.databind.json.JsonMapper;

class ChatCompanyContextTest {
    final UUID user=UUID.randomUUID(), company=UUID.randomUUID(), revision=UUID.randomUUID(), notice=UUID.randomUUID(), evidence=UUID.randomUUID();
    final CompanyProfileQueryService profiles=mock(CompanyProfileQueryService.class);
    final MembershipQueryService members=mock(MembershipQueryService.class);
    final AnalysisQueryApi analyses=mock(AnalysisQueryApi.class);
    final JsonMapper json=new JsonMapper();
    final ChatCompanyContext context=new ChatCompanyContext(profiles,members,analyses,json);
    final Map<String,Object> room=Map.of("company_id",company,"chat_data_basis","COMPANY_SHARED");
    @Test void announcement_room_reads_its_single_application_unit_analysis() {
        // 2026-11-17 운영: 공고 본건 화면에서 연 대화가 신청 단위에 붙은 분석을 못 찾아 "분석 결과 없음"으로 답했다.
        var repo=mock(a509.sai42.notice.query.NoticeQueryRepository.class);
        UUID unit=UUID.randomUUID(), other=UUID.randomUUID();
        when(repo.findApplicationUnits(notice)).thenReturn(List.of(
            new a509.sai42.notice.query.NoticeQueryRepository.UnitRow(unit,UUID.randomUUID(),"001",null,"단위",null),
            new a509.sai42.notice.query.NoticeQueryRepository.UnitRow(UUID.randomUUID(),UUID.randomUUID(),"002",null,"취소 단위","CANCELLED")));
        assertEquals(notice,context.analysisTarget(notice));
        context.setNotices(repo);
        assertEquals(unit,context.analysisTarget(notice));
        when(repo.findApplicationUnits(other)).thenReturn(List.of());
        assertEquals(other,context.analysisTarget(other));
        UUID many=UUID.randomUUID();
        when(repo.findApplicationUnits(many)).thenReturn(List.of(
            new a509.sai42.notice.query.NoticeQueryRepository.UnitRow(UUID.randomUUID(),UUID.randomUUID(),"001",null,"a",null),
            new a509.sai42.notice.query.NoticeQueryRepository.UnitRow(UUID.randomUUID(),UUID.randomUUID(),"002",null,"b",null)));
        assertEquals(many,context.analysisTarget(many));
    }
    @Test void replayAcceptsLegacyKeyOrderButStillRejectsChangedSummaryFacts() {
        performance(SourceCoverage.CollectionState.SUCCEEDED,false);
        var sources=new ChatSources(mock(NoticeChatQueryService.class),profiles,members,json,null,context);
        var current=sources.load(user,room);
        var summary=new LinkedHashMap<>(current.getFirst());
        var parsed=json.readValue((String)summary.get("text"),Map.class);
        var reversed=new TreeMap<String,Object>(Comparator.reverseOrder());reversed.putAll(parsed);
        String legacy=json.writeValueAsString(reversed);
        summary.put("text",legacy);summary.put("version",ChatPolicy.hash(legacy));
        assertNotEquals(current.getFirst().get("text"),legacy);
        assertTrue(sources.stillAllowed(user,room,List.of(summary)));
        reversed.put("hasOmittedRecords",true);
        String changed=json.writeValueAsString(reversed);
        summary.put("text",changed);summary.put("version",ChatPolicy.hash(changed));
        assertFalse(sources.stillAllowed(user,room,List.of(summary)));
    }
    void performance(SourceCoverage.CollectionState state, boolean recordPresent) {
        Instant basis=Instant.parse("2026-11-12T00:00:00Z");
        var p=new CompanyProfileSnapshot(company,DataBasis.COMPANY_SHARED,revision,4,"hash",basis,List.of(),List.of());
        when(profiles.findLatestProfile(company,DataBasis.COMPANY_SHARED)).thenReturn(Optional.of(p));
        var record=new PerformanceRecord(UUID.randomUUID(),PerformanceRecord.PerformanceType.RND_PROJECT,"합성 비공개 과제 제목",null,null,null,null,null,"NTIS_PROJECT","PUBLIC_SOURCE_CONFIRMED").withEvidence(List.of(evidence),null);
        var snapshot=new PerformanceSnapshot(company,DataBasis.COMPANY_SHARED,revision,4,basis,recordPresent?List.of(record):List.of(),
            List.of(new SourceCoverage("NTIS_PROJECT",state,state==SourceCoverage.CollectionState.NOT_COLLECTED?null:basis,null,List.of(),null,null)));
        when(profiles.findPerformanceSnapshot(company,DataBasis.COMPANY_SHARED,revision)).thenReturn(Optional.of(snapshot));
        when(profiles.findEvidenceAvailability(company,DataBasis.COMPANY_SHARED,revision,List.of(evidence)))
            .thenReturn(List.of(new EvidenceAvailability(evidence,EvidenceAvailability.Status.AVAILABLE,EvidenceAvailability.SourceStatus.AVAILABLE,null)));
    }
    AnalysisDetailResult analysis(String validity) {
        var a=mock(AnalysisDetailResult.class);
        when(a.currentValidity()).thenReturn(validity);when(a.analysisId()).thenReturn(UUID.randomUUID());
        when(a.recommendation()).thenReturn(new LinkedHashMap<>(Map.of("taskFitCoverage",Map.of("inputLimit","PROJECTS_EXCLUDED"))));
        a.recommendation().put("score",null);
        when(a.eligibilityConditions()).thenReturn(List.of(new AnalysisDetailResult.EligibilityCondition(UUID.randomUUID(),"PERFORMANCE","완료 실적",1,null,false,"COMPANY_INFO_REQUIRED",null,null,"완료일 입력 필요",null,List.of(),null)));
        when(a.taskMatches()).thenReturn(List.of(Map.of("relevance","DIRECT","comparable",true)));
        when(analyses.detail(user,company,notice)).thenReturn(a);return a;
    }
    @Test void ntis_is_project_evidence_and_never_assumes_completion() {
        performance(SourceCoverage.CollectionState.SUCCEEDED,true);
        var result=context.load(user,room);assertEquals(2,result.size());
        String text=result.toString();assertTrue(text.contains("NTIS_PROJECT"));assertTrue(text.contains("\"completionStatus\":null"));
        assertTrue(text.contains("\"NTIS_PROJECT\":1"));
        assertEquals(List.of(evidence.toString()),result.stream().filter(s->s.get("evidenceId").toString().startsWith("performance-record:")).findFirst().orElseThrow().get("revisionEvidenceIds"));
        verify(profiles,never()).findPerformanceRecords(any(),any());
    }
    @Test void unavailable_evidence_is_omitted_and_old_answer_becomes_unreadable() {
        performance(SourceCoverage.CollectionState.SUCCEEDED,true);
        var sources=new ChatSources(mock(NoticeChatQueryService.class),profiles,members,json,null,context);
        var old=sources.load(user,room);assertTrue(sources.stillAllowed(user,room,old));
        when(profiles.findEvidenceAvailability(company,DataBasis.COMPANY_SHARED,revision,List.of(evidence)))
            .thenReturn(List.of(new EvidenceAvailability(evidence,EvidenceAvailability.Status.BLOCKED,EvidenceAvailability.SourceStatus.AVAILABLE,"excluded")));
        assertFalse(sources.stillAllowed(user,room,old));
        String now=context.load(user,room).toString();assertFalse(now.contains("합성 비공개 과제 제목"));assertTrue(now.contains("\"hasOmittedRecords\":true"));
    }
    @Test void public_room_never_queries_private_context_even_after_membership_changes() {
        assertTrue(context.load(user,Map.of("company_id",company,"chat_data_basis","PUBLIC_ONLY","opportunity_id",notice)).isEmpty());
        verifyNoInteractions(profiles,analyses);verify(members).requirePublicViewer(user,company);
    }
    @Test void authorization_failure_happens_before_data_queries() {
        doThrow(new IllegalStateException("denied")).when(members).requireConnectedMember(user,company);
        assertThrows(IllegalStateException.class,()->context.load(user,room));verifyNoInteractions(profiles,analyses);
    }
    @Test void not_collected_and_successful_empty_are_distinct() {
        performance(SourceCoverage.CollectionState.NOT_COLLECTED,false);
        assertTrue(context.load(user,room).toString().contains("NOT_COLLECTED"));
        performance(SourceCoverage.CollectionState.SUCCEEDED,false);
        assertTrue(context.load(user,room).toString().contains("SUCCEEDED"));
    }
    @Test void missing_snapshot_is_not_zero_and_query_failure_is_not_empty() {
        assertTrue(context.load(user,room).toString().contains("NOT_READY"));
        when(profiles.findLatestProfile(any(),any())).thenThrow(new IllegalStateException("unavailable"));
        assertThrows(IllegalStateException.class,()->context.load(user,room));
    }
    @Test void invalidated_and_no_result_never_copy_old_judgments() {
        for(String state:List.of("INVALIDATED","NO_RESULT")) {
            analysis(state);var r=context.load(user,Map.of("company_id",company,"opportunity_id",notice));
            String text=r.toString();assertTrue(text.contains(state));assertFalse(text.contains("COMPANY_INFO_REQUIRED"));assertFalse(text.contains("DIRECT"));
        }
    }
    @Test void valid_and_review_required_preserve_status_null_score_and_input_limit() {
        for(String state:List.of("CURRENT","REVIEW_REQUIRED")) {
            analysis(state);var r=context.load(user,Map.of("company_id",company,"opportunity_id",notice));
            String text=r.toString();assertTrue(text.contains("COMPANY_INFO_REQUIRED"));assertTrue(text.contains("PROJECTS_EXCLUDED"));assertTrue(text.contains("\"score\":null"));
            assertTrue(r.stream().filter(s->s.get("evidenceId").toString().startsWith("analysis-")).allMatch(s->s.get("text").toString().contains(state)));
        }
    }
    @Test void changed_analysis_invalidates_saved_context() {
        var room=Map.<String,Object>of("company_id",company,"opportunity_id",notice);
        analysis("CURRENT");var sources=new ChatSources(mock(NoticeChatQueryService.class),profiles,members,json,null,context);
        var old=sources.load(user,room);analysis("INVALIDATED");assertFalse(sources.stillAllowed(user,room,old));
    }
    @Test void employee_question_keeps_authorized_profile_among_notice_candidates() {
        List<Map<String,Object>> candidates=new ArrayList<>();
        for(int i=0;i<20;i++)candidates.add(Map.of("evidenceId","notice:"+i,"text","직원 인원 조건 공고","sourceType","NOTICE_DOCUMENT"));
        candidates.add(Map.of("evidenceId","profile:item","text","{\"field\":\"employeeCount\",\"value\":65}","title","employeeCount","sourceType","COMPANY_PROFILE"));
        assertEquals("profile:item",ChatRetrieval.rank("우리 회사 직원 몇 명?",candidates).getFirst().get("evidenceId"));
    }
    @Test void status_summaries_survive_many_high_scoring_notices() {
        performance(SourceCoverage.CollectionState.SUCCEEDED,true);analysis("NO_RESULT");
        var all=new ArrayList<>(context.load(user,Map.of("company_id",company,"opportunity_id",notice)));
        for(int i=0;i<20;i++)all.add(Map.of("evidenceId","notice:"+i,"text","공고 실적 조건 확인"));
        var selected=ChatRetrieval.rank("공고 실적 조건 확인",all).subList(0,6);
        assertTrue(selected.stream().anyMatch(s->s.get("evidenceId").toString().startsWith("performance-summary:")));
        assertTrue(selected.stream().anyMatch(s->s.get("evidenceId").toString().startsWith("analysis-summary:")));
    }
    Map<String,Object> analysisRoom() {return Map.of("company_id",company,"opportunity_id",notice);}
    @SuppressWarnings("unchecked")
    Map<String,Object> summary(List<Map<String,Object>> sources) {
        return json.readValue((String)sources.stream().filter(e->e.get("evidenceId").toString().startsWith("analysis-summary:")).findFirst().orElseThrow().get("text"),Map.class);
    }
    @Test void recommendation_uses_actual_contract_names_and_preserves_masked_reason_and_score_metadata() {
        var a=analysis("CURRENT");
        a.recommendation().put("eligibilityStatus","SATISFIED");a.recommendation().put("taskFit","HIGH");
        a.recommendation().put("reason","확인된 추천 이유");
        a.recommendation().put("score",Map.of("total",80,"notEvaluableItemCount",2,"notEvaluablePoints",20));
        var recommendation=(Map<?,?>)summary(context.load(user,analysisRoom())).get("recommendation");
        assertEquals("SATISFIED",recommendation.get("eligibilityStatus"));assertFalse(recommendation.containsKey("eligibility"));
        assertEquals("HIGH",recommendation.get("taskFit"));assertEquals("확인된 추천 이유",recommendation.get("reason"));
        assertEquals(2,((Map<?,?>)recommendation.get("score")).get("notEvaluableItemCount"));
        a.recommendation().put("reason",null);
        recommendation=(Map<?,?>)summary(context.load(user,analysisRoom())).get("recommendation");
        assertTrue(recommendation.containsKey("reason"));assertNull(recommendation.get("reason"));
    }
    @Test void no_result_preserves_progress_scope_reason_requestability_and_public_basis() {
        var a=analysis("NO_RESULT");when(a.reason()).thenReturn("OUTSIDE_CURRENT_INTEREST_SCOPE");
        when(a.analysisRequestable()).thenReturn(false);when(a.dataBasis()).thenReturn(DataBasis.PUBLIC_ONLY);
        for(String job:List.of("QUEUED","RUNNING","FAILED")) {
            when(a.jobStatus()).thenReturn(job);var summary=summary(context.load(user,analysisRoom()));
            assertEquals(job,summary.get("jobStatus"));assertEquals("OUTSIDE_CURRENT_INTEREST_SCOPE",summary.get("reason"));
            assertEquals(false,summary.get("analysisRequestable"));assertEquals("PUBLIC_ONLY",summary.get("dataBasis"));
        }
    }
    @Test void oversized_conditions_and_tasks_are_counted_but_not_disclosed() {
        var a=analysis("CURRENT");var small=a.eligibilityConditions().getFirst();
        var big=new AnalysisDetailResult.EligibilityCondition(UUID.randomUUID(),"PERFORMANCE","large",1,null,false,"SATISFIED",null,null,"large",null,List.of("큰".repeat(1800)),null);
        when(a.eligibilityConditions()).thenReturn(List.of(small,big));
        when(a.taskMatches()).thenReturn(List.of(Map.of("requirementId","large","companyEvidence",List.of("큰".repeat(1800))),Map.of("requirementId","small","relevance","DIRECT")));
        var rows=context.load(user,analysisRoom());var summary=summary(rows);
        assertEquals(1,summary.get("omittedConditionCount"));assertEquals(1,summary.get("omittedTaskCount"));
        assertEquals(1,rows.stream().filter(r->r.get("evidenceId").toString().startsWith("analysis-condition:")).count());
        assertEquals(1,rows.stream().filter(r->r.get("evidenceId").toString().startsWith("analysis-task:")).count());
        assertFalse(rows.toString().contains("큰".repeat(1800)));
    }
    @Test void not_applicable_condition_keeps_null_status_and_summary_survives_large_reason() {
        var a=analysis("CURRENT");a.recommendation().put("reason","긴".repeat(1800));
        when(a.eligibilityConditions()).thenReturn(List.of(new AnalysisDetailResult.EligibilityCondition(UUID.randomUUID(),"PERFORMANCE","해당 없음",null,null,true,null,null,null,null,null,List.of(),null)));
        var rows=context.load(user,analysisRoom());var summary=summary(rows);
        assertEquals("CURRENT",summary.get("currentValidity"));assertEquals(true,summary.get("summaryDetailsOmitted"));
        assertEquals(0,summary.get("omittedConditionCount"));assertFalse(summary.containsKey("recommendation"));
        assertTrue(rows.toString().contains("\"notApplicable\":true"));assertTrue(rows.toString().contains("\"status\":null"));
    }
    @Test void detail_failure_keeps_performance_but_never_reuses_previous_analysis() {
        performance(SourceCoverage.CollectionState.SUCCEEDED,true);analysis("CURRENT");
        var sources=new ChatSources(mock(NoticeChatQueryService.class),profiles,members,json,null,context);
        var old=sources.load(user,analysisRoom());
        when(analyses.detail(user,company,notice)).thenThrow(new IllegalStateException("sensitive diagnostic must not leave server"));
        var rows=context.load(user,analysisRoom());var summary=summary(rows);
        assertEquals("UNAVAILABLE",summary.get("lookupStatus"));assertFalse(summary.containsKey("currentValidity"));
        assertTrue(rows.stream().anyMatch(r->r.get("evidenceId").toString().startsWith("performance-record:")));
        assertFalse(rows.toString().contains("sensitive diagnostic"));assertFalse(sources.stillAllowed(user,analysisRoom(),old));
    }
    @Test void detail_not_found_is_unavailable_but_authentication_and_authorization_still_fail_closed() {
        for(var error:List.of(a509.sai42.common.exception.CommonErrorCode.RESOURCE_NOT_FOUND,
                a509.sai42.common.exception.CommonErrorCode.AUTHENTICATION_REQUIRED,a509.sai42.common.exception.CommonErrorCode.COMPANY_ACCESS_DENIED)) {
            doThrow(new a509.sai42.common.exception.BusinessException(error)).when(analyses).detail(user,company,notice);
            if(error==a509.sai42.common.exception.CommonErrorCode.RESOURCE_NOT_FOUND)
                assertEquals("UNAVAILABLE",summary(context.load(user,analysisRoom())).get("lookupStatus"));
            else assertThrows(a509.sai42.common.exception.BusinessException.class,()->context.load(user,analysisRoom()));
        }
    }
    @Test void lost_membership_during_detail_failure_cannot_continue_with_collected_company_data() {
        performance(SourceCoverage.CollectionState.SUCCEEDED,true);
        when(analyses.detail(user,company,notice)).thenAnswer(i->{
            doThrow(new a509.sai42.common.exception.BusinessException(a509.sai42.common.exception.CommonErrorCode.COMPANY_ACCESS_DENIED))
                .when(members).requireConnectedMember(user,company);
            throw new IllegalStateException("read failed");
        });
        assertThrows(a509.sai42.common.exception.BusinessException.class,()->context.load(user,analysisRoom()));
    }

    @Test void title_only_performance_reaches_top_six_among_many_notices() {
        var candidates=new ArrayList<Map<String,Object>>();
        candidates.add(Map.of("evidenceId","performance-summary:c","text","실적 요약"));
        candidates.add(Map.of("evidenceId","analysis-summary:n","text","분석 요약"));
        for(int i=0;i<20;i++)candidates.add(Map.of("evidenceId","notice:"+i,"text","공고 관련 실적 확인","sourceType","NOTICE_DOCUMENT"));
        candidates.add(Map.of("evidenceId","performance-record:r","text","합성 영상분석 기술개발","sourceType","COMPANY_PROFILE"));
        var selected=ChatRetrieval.rank("공고 관련 실적 확인",candidates).subList(0,6);
        assertTrue(selected.stream().anyMatch(s->"performance-record:r".equals(s.get("evidenceId"))));
        assertTrue(selected.stream().anyMatch(s->"NOTICE_DOCUMENT".equals(s.get("sourceType"))));
        assertTrue(selected.stream().anyMatch(s->"analysis-summary:n".equals(s.get("evidenceId"))));
    }
    @Test void generic_question_compares_record_titles_with_notice_terms() {
        var candidates=new ArrayList<Map<String,Object>>();
        candidates.add(Map.of("evidenceId","notice:n","text","영상분석 판독 플랫폼 개발","sourceType","NOTICE_DOCUMENT"));
        for(int i=0;i<5;i++)candidates.add(Map.of("evidenceId","performance-record:other"+i,"text","합성 물류 운송 연구","sourceType","COMPANY_PROFILE"));
        candidates.add(Map.of("evidenceId","performance-record:relevant","text","합성 영상분석 판독 기술개발","sourceType","COMPANY_PROFILE"));
        var records=ChatRetrieval.rank("이 공고에 관련된 실적은?",candidates).stream()
            .filter(c->c.get("evidenceId").toString().startsWith("performance-record:")).toList();
        assertEquals("performance-record:relevant",records.getFirst().get("evidenceId"));
    }

}
