package a509.sai42.notice.structuring;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;

/** 운영자용 공고 구조화 실행기 현황(읽기 전용, {@link NoticeStructuringStatusService}). */
@RestController
class NoticeStructuringStatusController {

	static final String PATH = "/api/v1/operator/notice-structuring/status";

	private final NoticeStructuringStatusService service;

	NoticeStructuringStatusController(NoticeStructuringStatusService service) {
		this.service = service;
	}

	@GetMapping(PATH)
	ApiResponse<NoticeStructuringStatusService.Status> status(@CurrentUser UUID userId,
		@RequestParam(required = false) Integer hours) {
		return ApiResponse.ok(service.status(userId, hours));
	}
}
