package a509.sai42.recommendation;

import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.core.MethodParameter;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.exception.GlobalExceptionHandler;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.recommendation.controller.RecommendationListController;
import a509.sai42.recommendation.dto.RecommendationFilters;
import a509.sai42.recommendation.dto.response.RecommendationCardResponse;
import a509.sai42.recommendation.service.RecommendationListQueryService;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.mockito.Mockito.*;

class RecommendationHttpContractTest {
    UUID user=UUID.randomUUID(),company=UUID.randomUUID();
    RecommendationListQueryService service=mock(RecommendationListQueryService.class);
    MockMvc mvc;
    String path() {return "/api/v1/companies/"+company+"/recommendations";}
    @BeforeEach void setup() {
        mvc=MockMvcBuilders.standaloneSetup(new RecommendationListController(service))
            .setControllerAdvice(new GlobalExceptionHandler()).setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                public boolean supportsParameter(MethodParameter p) {return p.hasParameterAnnotation(CurrentUser.class);}
                public Object resolveArgument(MethodParameter p,ModelAndViewContainer m,NativeWebRequest r,WebDataBinderFactory f) {return user;}
            }).build();
    }
    @Test void defaultQueryReturnsCommonCursorEnvelopeWithScoreButNoRank() throws Exception {
        var card=new RecommendationCardResponse(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),"title","org","PRIORITY_REVIEW",
            "SATISFIED","HIGH",null,false,false,null,"SUCCEEDED","CURRENT",DataBasis.COMPANY_SHARED,1,null,
            new RecommendationCardResponse.Score(new java.math.BigDecimal("82.5"),new java.math.BigDecimal("3")));
        when(service.page(user,company,new RecommendationFilters(null,null,null),null,20)).thenReturn(page(List.of(card),null,false));
        mvc.perform(get(path()).param("dataBasis","PUBLIC_ONLY")).andExpect(status().isOk())
            .andExpect(jsonPath("$.success").value(true)).andExpect(jsonPath("$.data.items[0].group").value("PRIORITY_REVIEW"))
            .andExpect(jsonPath("$.data.items[0].dataBasis").value("COMPANY_SHARED"))
            // 11-10 점수 공개: 정렬에 쓰는 공식·가산 합계와 총점. 순위 숫자는 여전히 주지 않는다
            .andExpect(jsonPath("$.data.items[0].score.official").value(82.5)).andExpect(jsonPath("$.data.items[0].score.bonus").value(3))
            // 최종 총점은 소수 첫째 자리에서 반올림한 정수(11-16): 82.5 + 3 = 85.5 → 86
            .andExpect(jsonPath("$.data.items[0].score.total").value(86))
            .andExpect(jsonPath("$.data.items[0].score.notEvaluableItemCount").value(0)).andExpect(jsonPath("$.data.items[0].score.notEvaluablePoints").value(0)).andExpect(jsonPath("$.data.items[0].rank").doesNotExist())
            .andExpect(jsonPath("$.data.hasNext").value(false))
            // 11-10 회사 단위 진행 상태: 목록과 같은 응답에 함께 온다
            .andExpect(jsonPath("$.data.analysisState.queued").value(2)).andExpect(jsonPath("$.data.analysisState.processing").value(1))
            .andExpect(jsonPath("$.data.analysisState.interestConfigured").value(true))
            // 정정 신호가 없으면 칸은 있고 값은 null(FE 11-08)
            .andExpect(jsonPath("$.data.items[0].pendingNoticeCorrection").hasJsonPath())
            .andExpect(jsonPath("$.data.items[0].pendingNoticeCorrection").isEmpty());
        verify(service).page(user,company,new RecommendationFilters(null,null,null),null,20);
    }
    @Test void cardCarriesThePendingNoticeCorrectionSignal() throws Exception {
        var signal=new a509.sai42.analysis.api.PendingNoticeCorrection("002",java.time.Instant.parse("2026-11-08T12:00:00Z"),
            List.of("amount/ALLOCATED_BUDGET","schedule/BID_CLOSE"));
        var card=new RecommendationCardResponse(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),"title","org","PRIORITY_REVIEW",
            "SATISFIED","HIGH",null,false,false,null,"SUCCEEDED","CURRENT",DataBasis.COMPANY_SHARED,1,signal);
        when(service.page(user,company,new RecommendationFilters(null,null,null),null,20)).thenReturn(page(List.of(card),null,false));
        mvc.perform(get(path())).andExpect(status().isOk())
            .andExpect(jsonPath("$.data.items[0].pendingNoticeCorrection.order").value("002"))
            .andExpect(jsonPath("$.data.items[0].pendingNoticeCorrection.detectedAt").value("2026-11-08T12:00:00Z"))
            .andExpect(jsonPath("$.data.items[0].pendingNoticeCorrection.changedFields[1]").value("schedule/BID_CLOSE"))
            .andExpect(jsonPath("$.data.items[0].score").hasJsonPath()).andExpect(jsonPath("$.data.items[0].score").isEmpty());
    }
    @Test void filtersUseSpecifiedNamesAndInvalidInputsNeverReachQueryService() throws Exception {
        when(service.page(any(),any(),any(),any(),anyInt())).thenReturn(page(List.of(),null,false));
        mvc.perform(get(path()).param("group[]","FIT_REVIEW").param("size","100")).andExpect(status().isOk());
        verify(service).page(user,company,new RecommendationFilters(Set.of("FIT_REVIEW"),null,null),null,100);
        reset(service);
        mvc.perform(get(path()).param("size","101")).andExpect(status().isBadRequest());
        mvc.perform(get(path()).param("group[]","UNKNOWN")).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    static a509.sai42.recommendation.dto.response.RecommendationPageResponse page(List<RecommendationCardResponse> items,String next,boolean more) {
        return new a509.sai42.recommendation.dto.response.RecommendationPageResponse(items,next,more,
            new a509.sai42.recommendation.dto.response.RecommendationPageResponse.AnalysisState(2,1,true));
    }
}
