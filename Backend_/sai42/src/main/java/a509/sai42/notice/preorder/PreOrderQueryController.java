package a509.sai42.notice.preorder;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.notice.preorder.PreOrderQueryService.NoticePreOrders;
import a509.sai42.notice.preorder.PreOrderQueryService.OrderPlanDetail;
import a509.sai42.notice.preorder.PreOrderQueryService.OrderPlanItem;
import a509.sai42.notice.preorder.PreOrderQueryService.PreSpecDetail;
import a509.sai42.notice.preorder.PreOrderQueryService.PreSpecItem;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * 사전 탐색 정보(NTC-009): 사전규격·발주계획 목록·상세, 공고에 연결된 사전규격·발주계획. 로그인 사용자 공통 공개 자료다.
 */
@RestController
class PreOrderQueryController {

	static final String BASE = "/api/v1/pre-notices";

	private final PreOrderQueryService service;

	PreOrderQueryController(PreOrderQueryService service) {
		this.service = service;
	}

	@GetMapping(BASE + "/pre-specs")
	ApiResponse<CursorPage<PreSpecItem>> preSpecs(@CurrentUser UUID userId,
		@RequestParam(required = false) @Size(max = 100) String keyword,
		@RequestParam(required = false) @Size(max = 20) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(service.preSpecs(keyword, cursor, size));
	}

	@GetMapping(BASE + "/pre-specs/{preSpecId}")
	ApiResponse<PreSpecDetail> preSpec(@CurrentUser UUID userId, @PathVariable UUID preSpecId) {
		return ApiResponse.ok(service.preSpec(preSpecId));
	}

	@GetMapping(BASE + "/order-plans")
	ApiResponse<CursorPage<OrderPlanItem>> orderPlans(@CurrentUser UUID userId,
		@RequestParam(required = false) @Size(max = 100) String keyword,
		@RequestParam(required = false) @Size(max = 20) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(service.orderPlans(keyword, cursor, size));
	}

	@GetMapping(BASE + "/order-plans/{orderPlanId}")
	ApiResponse<OrderPlanDetail> orderPlan(@CurrentUser UUID userId, @PathVariable UUID orderPlanId) {
		return ApiResponse.ok(service.orderPlan(orderPlanId));
	}

	@GetMapping("/api/v1/notices/{noticeId}/pre-notices")
	ApiResponse<NoticePreOrders> forNotice(@CurrentUser UUID userId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(service.forNotice(userId, noticeId));
	}
}
