package a509.sai42.notice.review;

import java.util.UUID;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.notice.review.NoticeReviewService.Request;
import a509.sai42.notice.review.NoticeReviewService.Result;

/**
 * 운영자 공고 버전 수동 검수(MVP 검수 경로). {@code sai42.notice.review.enabled=false}(기본)면 503.
 */
@RestController
class NoticeReviewController {

	static final String PATH = "/api/v1/operator/notice-versions/{noticeVersionId}/review";

	private final NoticeReviewService service;

	NoticeReviewController(NoticeReviewService service) {
		this.service = service;
	}

	@PostMapping(PATH)
	ApiResponse<Result> review(@CurrentUser UUID userId, @PathVariable UUID noticeVersionId, @RequestBody Request request) {
		return ApiResponse.ok(service.review(userId, noticeVersionId, request));
	}
}
