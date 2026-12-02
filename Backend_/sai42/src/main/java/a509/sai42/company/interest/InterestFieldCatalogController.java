package a509.sai42.company.interest;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.interest.InterestFieldCatalog.InterestFieldGroup;

/**
 * 관심 분야 코드 목록. 가입 화면에서 쓰므로 로그인 없이 조회한다.
 * 코드가 수십 개라 페이지를 나누지 않지만 목록 형식(API 명세 3.2)을 맞추려고 nextCursor null·hasNext false로 준다.
 */
@RestController
class InterestFieldCatalogController {

	static final String PATH = "/api/v1/interest-fields";

	private final InterestFieldCatalog catalog;

	InterestFieldCatalogController(InterestFieldCatalog catalog) {
		this.catalog = catalog;
	}

	@GetMapping(PATH)
	ApiResponse<CursorPage<InterestFieldGroup>> list() {
		return ApiResponse.ok(new CursorPage<>(catalog.groups(), null, false));
	}
}
