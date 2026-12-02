package a509.sai42.company.outbox;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.outbox.ReanalysisDispatchService.DispatchView;

/**
 * 재분석 요청 전달 상태 조회(API 명세 6.20). 변경 API 응답의 dispatchRequestId로 `reanalysis` 모듈 전달 여부를 확인한다.
 */
@RestController
class ReanalysisDispatchController {

	static final String PATH = "/api/v1/companies/{companyId}/reanalysis-dispatches/{dispatchRequestId}";

	private final ReanalysisDispatchService dispatchService;

	ReanalysisDispatchController(ReanalysisDispatchService dispatchService) {
		this.dispatchService = dispatchService;
	}

	@GetMapping(PATH)
	ApiResponse<DispatchView> find(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID dispatchRequestId) {
		return ApiResponse.ok(dispatchService.find(userId, companyId, dispatchRequestId));
	}
}
