package a509.sai42.notice.hidden;

import java.util.UUID;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.notice.hidden.HiddenNoticeViews.Hidden;
import a509.sai42.notice.hidden.HiddenNoticeViews.HiddenItem;
import a509.sai42.notice.hidden.HiddenNoticeViews.Unhidden;
import jakarta.validation.constraints.Size;

/**
 * 개인 숨김·해제·숨긴 공고 목록. 경로는 개인 저장(7.3)과 같은 모양이다.
 */
@RestController
class HiddenNoticeController {

	static final String HIDDEN_PATH = "/api/v1/users/me/hidden-notices";

	private final HiddenNoticeService service;

	HiddenNoticeController(HiddenNoticeService service) {
		this.service = service;
	}

	@PutMapping(HIDDEN_PATH + "/{noticeId}")
	ApiResponse<Hidden> hide(@CurrentUser UUID userId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(service.hide(userId, noticeId));
	}

	@DeleteMapping(HIDDEN_PATH + "/{noticeId}")
	ApiResponse<Unhidden> unhide(@CurrentUser UUID userId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(service.unhide(userId, noticeId));
	}

	@GetMapping(HIDDEN_PATH)
	ApiResponse<CursorPage<HiddenItem>> list(@CurrentUser UUID userId,
		@RequestParam(required = false) @Size(max = 300) String cursor,
		@RequestParam(defaultValue = "20") int size) {
		return ApiResponse.ok(service.list(userId, cursor, size));
	}
}
