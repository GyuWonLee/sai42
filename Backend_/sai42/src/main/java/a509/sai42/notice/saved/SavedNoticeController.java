package a509.sai42.notice.saved;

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
import a509.sai42.notice.saved.SavedNoticeService.Result;
import a509.sai42.notice.saved.SavedNoticeViews.Released;
import a509.sai42.notice.saved.SavedNoticeViews.Saved;
import a509.sai42.notice.saved.SavedNoticeViews.SavedItem;
import a509.sai42.notice.saved.SavedNoticeViews.UserState;
import jakarta.validation.constraints.Size;

/**
 * 개인 저장(API 7.3)·공고 사용자 상태(DTL-008).
 */
@RestController
class SavedNoticeController {

	static final String SAVED_PATH = "/api/v1/users/me/saved-notices";
	static final String USER_STATE_PATH = "/api/v1/notices/{noticeId}/user-state";

	private final SavedNoticeService service;

	SavedNoticeController(SavedNoticeService service) {
		this.service = service;
	}

	@PutMapping(SAVED_PATH + "/{noticeId}")
	ApiResponse<Saved> save(@CurrentUser UUID userId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(service.save(userId, noticeId));
	}

	@DeleteMapping(SAVED_PATH + "/{noticeId}")
	ApiResponse<Released> release(@CurrentUser UUID userId, @PathVariable UUID noticeId,
		@RequestParam(required = false) UUID companyId) {
		Result<Released> result = service.release(userId, noticeId, companyId);
		return ApiResponse.ok(result.data(), result.warnings());
	}

	@GetMapping(SAVED_PATH)
	ApiResponse<CursorPage<SavedItem>> list(@CurrentUser UUID userId,
		@RequestParam(required = false) @Size(max = 300) String cursor,
		@RequestParam(defaultValue = "20") int size) {
		return ApiResponse.ok(service.list(userId, cursor, size));
	}

	@GetMapping(USER_STATE_PATH)
	ApiResponse<UserState> userState(@CurrentUser UUID userId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(service.userState(userId, noticeId));
	}
}
