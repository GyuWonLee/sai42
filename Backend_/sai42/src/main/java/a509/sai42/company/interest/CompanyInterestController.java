package a509.sai42.company.interest;

import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.interest.CompanyInterestService.InterestChange;
import a509.sai42.company.interest.CompanyInterestService.InterestView;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 기업 관심 분야 조회·변경(CMP-006).
 */
@RestController
class CompanyInterestController {

	static final String PATH = "/api/v1/companies/{companyId}/interests";

	private final CompanyInterestService interestService;

	CompanyInterestController(CompanyInterestService interestService) {
		this.interestService = interestService;
	}

	@GetMapping(PATH)
	ApiResponse<InterestView> view(@CurrentUser UUID userId, @PathVariable UUID companyId) {
		return ApiResponse.ok(interestService.view(userId, companyId));
	}

	/**
	 * 목록 전체를 바꾼다. 같은 목록을 다시 보내면 changed false로 현재 상태를 돌려준다.
	 */
	@PutMapping(PATH)
	ApiResponse<InterestChange> replace(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@Valid @RequestBody InterestChangeRequest request) {
		return ApiResponse.ok(interestService.replace(userId, companyId, request.interestIndustries()));
	}

	/**
	 * @param interestIndustries 관심 분야 코드(가입 6.2와 같은 이름). 기술 분야를 1개 이상 포함
	 */
	record InterestChangeRequest(@NotNull @Size(min = 1, max = 100) List<@NotBlank String> interestIndustries) {
	}
}
