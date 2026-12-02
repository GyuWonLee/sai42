package a509.sai42.analysis.job.controller;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.analysis.job.dto.AnalysisJobStatusResponse;
import a509.sai42.analysis.job.service.AnalysisJobQueryService;

@RestController
@RequestMapping("/api/v1/companies/{companyId}/analysis-jobs")
public class AnalysisJobController {
    private final AnalysisJobQueryService service;
    public AnalysisJobController(AnalysisJobQueryService service) { this.service = service; }
    @GetMapping("/{jobId}")
    public ApiResponse<AnalysisJobStatusResponse> get(@CurrentUser UUID userId,
        @PathVariable UUID companyId, @PathVariable UUID jobId) {
        return ApiResponse.ok(service.get(userId, companyId, jobId));
    }
}
