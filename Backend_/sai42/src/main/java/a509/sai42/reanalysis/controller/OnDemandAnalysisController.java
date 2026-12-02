package a509.sai42.reanalysis.controller;

import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.reanalysis.service.OnDemandAnalysisService;

@RestController
public class OnDemandAnalysisController {
    private final OnDemandAnalysisService service;
    public OnDemandAnalysisController(OnDemandAnalysisService service) {this.service=service;}
    @PostMapping("/api/v1/companies/{companyId}/notices/{noticeId}/analysis-jobs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<OnDemandAnalysisService.Accepted> request(@CurrentUser UUID user,
        @PathVariable UUID companyId,@PathVariable UUID noticeId) {
        return ApiResponse.ok(service.request(user,companyId,noticeId));
    }
}
