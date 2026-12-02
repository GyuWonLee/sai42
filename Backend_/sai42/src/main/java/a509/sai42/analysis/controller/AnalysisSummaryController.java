package a509.sai42.analysis.controller;

import java.util.List;
import java.util.UUID;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.*;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.analysis.api.*;

@RestController
public class AnalysisSummaryController {
    public record BatchRequest(@NotNull @Size(max=100) List<@NotNull UUID> noticeIds) {}
    private final AnalysisQueryApi service;
    public AnalysisSummaryController(AnalysisQueryApi service) { this.service=service; }
    @PostMapping("/api/v1/companies/{companyId}/notice-analysis-summaries/batch")
    public ApiResponse<List<AnalysisSummaryResult>> get(@CurrentUser UUID user,@PathVariable UUID companyId,@Valid @RequestBody BatchRequest request) {
        return ApiResponse.ok(service.summaries(user,companyId,request.noticeIds()));
    }
}
