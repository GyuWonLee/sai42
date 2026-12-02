package a509.sai42.notice.query;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.notice.query.NoticeQueryService.ListQuery;
import a509.sai42.notice.query.NoticeViews.Detail;
import a509.sai42.notice.query.NoticeViews.ListItem;
import a509.sai42.notice.status.NoticeStatus;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * 전체 공고 목록·공고 기본 상세(API 7.1·7.2). 잘못된 enum·날짜 값은 공통 처리기가 400 INVALIDREQUEST로,
 * 범위·cursor·미지원 필터는 422 VALIDATION_ERROR(fieldErrors)로 돌려준다.
 */
@RestController
class NoticeQueryController {

	static final String PATH = "/api/v1/notices";

	private final NoticeQueryService notices;

	NoticeQueryController(NoticeQueryService notices) {
		this.notices = notices;
	}

	@GetMapping(PATH)
	ApiResponse<CursorPage<ListItem>> list(@CurrentUser UUID userId,
		@RequestParam(required = false) @Size(max = 100) String keyword,
		@RequestParam(required = false) Set<NoticeStatus> status,
		@RequestParam(required = false) List<String> industry,
		@RequestParam(required = false) List<String> region,
		@RequestParam(required = false) List<NoticeScope> scope,
		@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate deadlineFrom,
		@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate deadlineTo,
		@RequestParam(required = false) NoticeSort sort,
		@RequestParam(required = false) @Size(max = 300) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(notices.list(userId, new ListQuery(keyword, status, industry, region, scope, deadlineFrom,
			deadlineTo, sort, cursor, size)));
	}

	@GetMapping(PATH + "/{noticeId}")
	ApiResponse<Detail> get(@CurrentUser UUID userId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(notices.get(userId, noticeId));
	}
}
