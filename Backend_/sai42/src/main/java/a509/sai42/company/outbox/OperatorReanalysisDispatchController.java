package a509.sai42.company.outbox;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.outbox.OperatorReanalysisDispatchService.DeliveryStatus;
import a509.sai42.company.outbox.OperatorReanalysisDispatchService.DispatchItem;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * 운영자 재분석 요청(`company` outbox 138) 목록·다시 보내기. 서비스 운영자만.
 */
@RestController
class OperatorReanalysisDispatchController {

	static final String PATH = "/api/v1/operator/reanalysis-dispatches";

	private final OperatorReanalysisDispatchService dispatches;

	OperatorReanalysisDispatchController(OperatorReanalysisDispatchService dispatches) {
		this.dispatches = dispatches;
	}

	/**
	 * 최신순. 조건은 모두 선택이다(status가 없으면 모든 상태).
	 *
	 * @param size 기본 20, 최대 100
	 */
	@GetMapping(PATH)
	ApiResponse<CursorPage<DispatchItem>> list(@CurrentUser UUID userId,
		@RequestParam(required = false) DeliveryStatus status,
		@RequestParam(required = false) UUID companyId,
		@RequestParam(required = false) @Size(max = 200) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(dispatches.list(userId, status, companyId, cursor, size));
	}

	/**
	 * FAILED 요청을 다시 보낸다(시도 횟수 0, 마지막 오류 유지). 응답은 바뀐 항목이다.
	 */
	@PostMapping(PATH + "/{dispatchRequestId}/requeues")
	ApiResponse<DispatchItem> requeue(@CurrentUser UUID userId, @PathVariable UUID dispatchRequestId) {
		return ApiResponse.ok(dispatches.requeue(userId, dispatchRequestId));
	}
}
