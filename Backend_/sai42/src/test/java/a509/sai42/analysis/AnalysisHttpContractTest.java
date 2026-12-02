package a509.sai42.analysis;

import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.http.MediaType;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.*;
import a509.sai42.analysis.api.*;
import a509.sai42.analysis.controller.*;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.exception.GlobalExceptionHandler;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.response.CursorPage;
import a509.sai42.recommendation.controller.RecommendationChangeController;
import a509.sai42.recommendation.service.RecommendationChangeQueryService;
import a509.sai42.recommendation.dto.response.AnalysisChangeEvent;
import a509.sai42.recommendation.dto.response.AnalysisChangeEvent.*;
import a509.sai42.reanalysis.controller.OnDemandAnalysisController;
import a509.sai42.reanalysis.service.OnDemandAnalysisService;

/** HTTP binding/serialization only. CurrentUser is supplied here; service tests cover authorization. */
class AnalysisHttpContractTest {
    UUID user=UUID.randomUUID(),company=UUID.randomUUID(),notice=UUID.randomUUID();
    AnalysisQueryApi query=mock(AnalysisQueryApi.class);
    RecommendationChangeQueryService history=mock(RecommendationChangeQueryService.class);
    OnDemandAnalysisService onDemand=mock(OnDemandAnalysisService.class);
    a509.sai42.analysis.service.RequiredInformationQueryService required=mock(a509.sai42.analysis.service.RequiredInformationQueryService.class);
    MockMvc mvc;
    String path() {return "/api/v1/companies/"+company+"/notices/"+notice;}
    @BeforeEach void setup() {
        mvc=MockMvcBuilders.standaloneSetup(new AnalysisController(query),new AnalysisSummaryController(query),
            new RecommendationChangeController(history),new OnDemandAnalysisController(onDemand),new RequiredInformationController(required))
            .setControllerAdvice(new GlobalExceptionHandler()).setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                public boolean supportsParameter(MethodParameter parameter) {return parameter.hasParameterAnnotation(CurrentUser.class);}
                public Object resolveArgument(MethodParameter p,ModelAndViewContainer m,NativeWebRequest r,WebDataBinderFactory f) {return user;}
            }).build();
    }
    @Test void onDemandReturns202AndRealProcessingStatus() throws Exception {
        UUID job=UUID.randomUUID();when(onDemand.request(user,company,notice)).thenReturn(new OnDemandAnalysisService.Accepted(job,"PROCESSING",DataBasis.COMPANY_SHARED));
        mvc.perform(post(path()+"/analysis-jobs")).andExpect(status().isAccepted())
            .andExpect(jsonPath("$.data.analysisJobId").value(job.toString()))
            .andExpect(jsonPath("$.data.jobStatus").value("PROCESSING"));
    }
    @Test void historyUsesDefaultSizeAndPreservesUnknownVersionAndRetryabilityNulls() throws Exception {
        var event=new AnalysisChangeEvent("failure:"+UUID.randomUUID(),"ANALYSIS_FAILED",Instant.now(),"NOTICE_CORRECTED",
            new Versions(null,3L,7L),null,null,new Failure(UUID.randomUUID(),UUID.randomUUID(),new FailureError("INTERNAL_ERROR",null)));
        when(history.get(user,company,notice,null,20)).thenReturn(new CursorPage<>(List.of(event),null,false));
        mvc.perform(get(path()+"/analysis/changes")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].versions").value(org.hamcrest.Matchers.hasKey("noticeVersionId")))
            .andExpect(jsonPath("$.data.items[0].failure.error").value(org.hamcrest.Matchers.hasKey("retryable")))
            .andExpect(jsonPath("$.data.items[0].publication").doesNotExist());
    }
    @Test void batchRejectsMoreThan100BeforeService() throws Exception {
        String ids=String.join(",",Collections.nCopies(101,"\""+notice+"\""));
        mvc.perform(post("/api/v1/companies/"+company+"/notice-analysis-summaries/batch").contentType(MediaType.APPLICATION_JSON)
            .content("{\"noticeIds\":["+ids+"]}")).andExpect(status().is(422));
        verifyNoInteractions(query);
    }
    @Test void detailPathPassesAuthenticatedIdentityAndResourceIds() throws Exception {
        mvc.perform(get(path()+"/analysis")).andExpect(status().isOk());
        verify(query).detail(user,company,notice);
    }
    /** §14 회사 단위 필요 정보: 경로·인증 사용자 전달, 값이 없는 칸(documentType·parentNoticeId·reanalysis·requirement)도 키는 남긴다. */
    @Test void requiredInformationKeepsNullFieldsAndPassesIdentity() throws Exception {
        var ref=new RequiredInformationResult.NoticeRef(notice,null,"공고",Instant.parse("2026-11-20T09:00:00Z"),true,null);
        var item=new RequiredInformationResult.Item("COMPANY_SIZE:SMALL","COMPANY_SIZE","companySize",null,
            List.of(new AnalysisNoticeSource.Target("SMALL","소기업")),null,1,1,List.of(ref));
        when(required.requiredInformation(user,company)).thenReturn(new RequiredInformationResult(3L,List.of(item),
            List.of(new RequiredInformationResult.Unclassified(null,0,List.of(ref)))));
        mvc.perform(get("/api/v1/companies/"+company+"/required-information")).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.profileVersion").value(3))
            .andExpect(jsonPath("$.data.items[0].key").value("COMPANY_SIZE:SMALL"))
            .andExpect(jsonPath("$.data.items[0].requestedField").value("companySize"))
            .andExpect(jsonPath("$.data.items[0]").value(org.hamcrest.Matchers.hasKey("documentType")))
            .andExpect(jsonPath("$.data.items[0]").value(org.hamcrest.Matchers.hasKey("requirement")))
            .andExpect(jsonPath("$.data.items[0].targets[0].code").value("SMALL"))
            .andExpect(jsonPath("$.data.items[0].resolvesNoticeCount").value(1))
            .andExpect(jsonPath("$.data.items[0].notices[0]").value(org.hamcrest.Matchers.hasKey("parentNoticeId")))
            .andExpect(jsonPath("$.data.items[0].notices[0]").value(org.hamcrest.Matchers.hasKey("reanalysis")))
            .andExpect(jsonPath("$.data.items[0].notices[0].mandatory").value(true))
            .andExpect(jsonPath("$.data.unclassified[0].noticeCount").value(0));
        verify(required).requiredInformation(user,company);
    }
}
