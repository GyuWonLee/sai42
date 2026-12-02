package a509.sai42.notice.query;

import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.notice.query.NoticeHistoryService.Change;
import a509.sai42.notice.query.NoticeHistoryService.Document;
import a509.sai42.notice.query.NoticeHistoryService.Version;

/**
 * 공고 차수·버전 목록(NTC-001), 정정 전후 내용(NTC-006), 공고 첨부 목록(NTC-004) — API 명세 5.2.
 */
@RestController
class NoticeHistoryController {

	static final String BASE = "/api/v1/notices/{noticeId}";

	private final NoticeHistoryService service;

	NoticeHistoryController(NoticeHistoryService service) {
		this.service = service;
	}

	@GetMapping(BASE + "/versions")
	ApiResponse<List<Version>> versions(@CurrentUser UUID userId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(service.versions(userId, noticeId));
	}

	@GetMapping(BASE + "/changes")
	ApiResponse<List<Change>> changes(@CurrentUser UUID userId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(service.changes(userId, noticeId));
	}

	@GetMapping(BASE + "/documents")
	ApiResponse<List<Document>> documents(@CurrentUser UUID userId, @PathVariable UUID noticeId,
		@RequestParam(required = false) UUID versionId) {
		return ApiResponse.ok(service.documents(userId, noticeId, versionId));
	}
}
