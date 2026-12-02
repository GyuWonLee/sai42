package a509.sai42.company.affiliation.operator;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.affiliation.operator.OperatorSummaryService.CompanyItem;
import a509.sai42.company.affiliation.operator.OperatorSummaryService.Summary;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * 운영자 요약·가입 회사 목록. 서비스 운영자만.
 */
@RestController
class OperatorSummaryController {

	private final OperatorSummaryService summaries;

	OperatorSummaryController(OperatorSummaryService summaries) {
		this.summaries = summaries;
	}

	@GetMapping("/api/v1/operator/summary")
	ApiResponse<Summary> summary(@CurrentUser UUID userId) {
		return ApiResponse.ok(summaries.summary(userId));
	}

	/**
	 * @param keyword 사업자번호(하이픈 허용)나 기업명 일부
	 * @param size    기본 20, 최대 100
	 */
	@GetMapping("/api/v1/operator/companies")
	ApiResponse<CursorPage<CompanyItem>> companies(@CurrentUser UUID userId,
		@RequestParam(required = false) @Size(max = 100) String keyword,
		@RequestParam(required = false) @Size(max = 200) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(summaries.companies(userId, keyword, cursor, size));
	}
}
