package a509.sai42.company.profile.view;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.profile.view.CompanyProfileViewService.ProfileView;

/**
 * 기업 프로필 조회(API 명세 6.9).
 */
@RestController
class CompanyProfileViewController {

	static final String PATH = "/api/v1/companies/{companyId}/profile";

	private final CompanyProfileViewService viewService;

	CompanyProfileViewController(CompanyProfileViewService viewService) {
		this.viewService = viewService;
	}

	@GetMapping(PATH)
	ApiResponse<ProfileView> view(@CurrentUser UUID userId, @PathVariable UUID companyId) {
		return ApiResponse.ok(viewService.view(userId, companyId));
	}
}
