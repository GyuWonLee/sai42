package a509.sai42.company.adminchange;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.adminchange.AdminChangeReviewService.Decision;
import a509.sai42.company.adminchange.AdminChangeReviewService.ReviewView;
import a509.sai42.company.adminchange.AdminChangeReviewService.Status;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * 관리자 변경 재확인(관리자 이의제기 인정 뒤 새 관리자가 옛 관리자 자료를 유지·삭제). 기업 관리자만.
 */
@RestController
class AdminChangeReviewController {

	static final String PATH = "/api/v1/companies/{companyId}/admin-change-reviews";

	private final AdminChangeReviewService reviews;

	AdminChangeReviewController(AdminChangeReviewService reviews) {
		this.reviews = reviews;
	}

	/**
	 * 먼저 생긴 보류부터. 기본은 아직 정하지 않은 것.
	 *
	 * @param size 기본 20, 최대 100
	 */
	@GetMapping(PATH)
	ApiResponse<CursorPage<ReviewView>> list(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@RequestParam(defaultValue = "PENDING") Status status,
		@RequestParam(required = false) @Size(max = 200) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(reviews.list(userId, companyId, status, cursor, size));
	}

	/**
	 * 유지(KEEP)·삭제(DELETE). version은 목록에서 받은 값이며, 그사이 바뀌었으면 412다.
	 */
	@PatchMapping(PATH + "/{reviewId}")
	ApiResponse<ReviewView> decide(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID reviewId, @Valid @RequestBody DecisionRequest request) {
		return ApiResponse.ok(reviews.decide(userId, companyId, reviewId, request.decision(), request.version()));
	}

	record DecisionRequest(@NotNull Decision decision, @NotNull @PositiveOrZero Long version) {
	}
}
