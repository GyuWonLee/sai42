package a509.sai42.recommendation.controller;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.recommendation.dto.response.AnalysisChangeEvent;
import a509.sai42.recommendation.service.RecommendationChangeQueryService;

@RestController
@RequestMapping("/api/v1/companies/{companyId}/notices/{noticeId}/analysis/changes")
public class RecommendationChangeController {
    private final RecommendationChangeQueryService service;
    public RecommendationChangeController(RecommendationChangeQueryService service) { this.service=service; }
    @GetMapping
    public ApiResponse<CursorPage<AnalysisChangeEvent>> get(@CurrentUser UUID userId,
        @PathVariable UUID companyId, @PathVariable UUID noticeId,
        @RequestParam(required=false) String cursor, @RequestParam(defaultValue="20") int size) {
        return ApiResponse.ok(service.get(userId,companyId,noticeId,cursor,size));
    }
}
