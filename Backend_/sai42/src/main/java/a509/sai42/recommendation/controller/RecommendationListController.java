package a509.sai42.recommendation.controller;
import java.util.*;
import org.springframework.web.bind.annotation.*;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.response.*;
import a509.sai42.common.exception.*;
import a509.sai42.recommendation.dto.RecommendationFilters;
import a509.sai42.recommendation.dto.response.RecommendationCardResponse;
import a509.sai42.recommendation.service.RecommendationListQueryService;
@RestController
public class RecommendationListController {
    private final RecommendationListQueryService service;
    public RecommendationListController(RecommendationListQueryService service) { this.service=service; }
    @GetMapping("/api/v1/companies/{companyId}/recommendations")
    public ApiResponse<a509.sai42.recommendation.dto.response.RecommendationPageResponse> get(@CurrentUser UUID user,@PathVariable UUID companyId,
        @RequestParam(name="group[]",required=false) Set<String> groups,
        @RequestParam(name="jobStatus[]",required=false) Set<String> statuses,
        @RequestParam(name="currentValidity[]",required=false) Set<String> validity,
        @RequestParam(required=false) String cursor,@RequestParam(defaultValue="20") int size) {
        if(size<1 || size>100) throw new BusinessException(CommonErrorCode.INVALID_REQUEST);
        RecommendationFilters filters;
        try { filters=new RecommendationFilters(groups,statuses,validity); }
        catch(IllegalArgumentException ex) { throw new BusinessException(CommonErrorCode.INVALID_REQUEST); }
        return ApiResponse.ok(service.page(user,companyId,filters,cursor,size));
    }
}
