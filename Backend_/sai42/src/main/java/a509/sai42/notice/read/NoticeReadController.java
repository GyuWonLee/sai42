package a509.sai42.notice.read;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.notice.read.NoticeReadService.ReadState;

/**
 * 공고 읽음 기록·조회. 기록은 화면이 상세를 실제로 연 뒤에만 부른다.
 */
@RestController
class NoticeReadController {

	static final String VIEWS_PATH = "/api/v1/notices/{noticeId}/views";
	static final String READ_STATE_PATH = "/api/v1/notices/{noticeId}/read-state";

	private final NoticeReadService service;

	NoticeReadController(NoticeReadService service) {
		this.service = service;
	}

	@PostMapping(VIEWS_PATH)
	ApiResponse<ReadState> recordView(@CurrentUser UUID userId, @PathVariable UUID noticeId,
		@RequestBody ViewRequest request) {
		return ApiResponse.ok(service.recordView(userId, noticeId, request == null ? null : request.noticeVersionId()));
	}

	@GetMapping(READ_STATE_PATH)
	ApiResponse<ReadState> readState(@CurrentUser UUID userId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(service.readState(userId, noticeId));
	}

	/** @param noticeVersionId 연 상세의 {@code currentVersionId}(7.2) */
	record ViewRequest(UUID noticeVersionId) {
	}
}
