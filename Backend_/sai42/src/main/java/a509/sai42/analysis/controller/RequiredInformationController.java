package a509.sai42.analysis.controller;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.analysis.api.RequiredInformationResult;
import a509.sai42.analysis.service.RequiredInformationQueryService;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;

/** 회사 단위 필요 정보(§14, FE 요청 11-10). 공고마다 8.2를 부르지 않고 한 번에 받는다. */
@RestController
public class RequiredInformationController {

	private final RequiredInformationQueryService service;

	public RequiredInformationController(RequiredInformationQueryService service) {
		this.service = service;
	}

	@GetMapping("/api/v1/companies/{companyId}/required-information")
	public ApiResponse<RequiredInformationResult> get(@CurrentUser UUID user, @PathVariable UUID companyId) {
		return ApiResponse.ok(service.requiredInformation(user, companyId));
	}
}
