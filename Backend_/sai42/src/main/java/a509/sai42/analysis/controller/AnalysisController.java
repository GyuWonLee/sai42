package a509.sai42.analysis.controller;

import java.util.UUID;
import org.springframework.web.bind.annotation.*;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.analysis.api.*;

@RestController
public class AnalysisController {
    private final AnalysisQueryApi service;
    public AnalysisController(AnalysisQueryApi service) { this.service=service; }
    @GetMapping("/api/v1/companies/{companyId}/notices/{noticeId}/analysis")
    public ApiResponse<AnalysisDetailResult> get(@CurrentUser UUID user,@PathVariable UUID companyId,@PathVariable UUID noticeId) {
        return ApiResponse.ok(service.detail(user,companyId,noticeId));
    }
}
