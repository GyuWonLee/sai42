package a509.sai42.notice.memo;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.notice.memo.NoticeMemoService.Memo;
import a509.sai42.notice.memo.NoticeMemoService.MemoRequest;

/**
 * 공고별 기업 팀 메모(ERD 148 / ERD 부록 API 표: GET·POST /companies/{companyId}/notices/{noticeId}/memos,
 * PATCH·DELETE .../memos/{memoId}).
 */
@RestController
class NoticeMemoController {

	static final String BASE = "/api/v1/companies/{companyId}/notices/{noticeId}/memos";

	private final NoticeMemoService service;

	NoticeMemoController(NoticeMemoService service) {
		this.service = service;
	}

	@GetMapping(BASE)
	ApiResponse<List<Memo>> list(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(service.list(userId, companyId, noticeId));
	}

	@PostMapping(BASE)
	@ResponseStatus(HttpStatus.CREATED)
	ApiResponse<Memo> create(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID noticeId,
		@RequestBody(required = false) MemoRequest request) {
		return ApiResponse.ok(service.create(userId, companyId, noticeId, request == null ? null : request.body()));
	}

	@PatchMapping(BASE + "/{memoId}")
	ApiResponse<Memo> update(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID noticeId,
		@PathVariable UUID memoId, @RequestBody(required = false) MemoRequest request) {
		return ApiResponse.ok(service.update(userId, companyId, noticeId, memoId, request == null ? null : request.body(),
			request == null ? null : request.version()));
	}

	/** soft delete. version은 쿼리로 받는다(?version=). */
	@DeleteMapping(BASE + "/{memoId}")
	ApiResponse<Void> delete(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID noticeId,
		@PathVariable UUID memoId, @RequestParam(required = false) Long version) {
		service.delete(userId, companyId, noticeId, memoId, version);
		return ApiResponse.ok(null);
	}
}
