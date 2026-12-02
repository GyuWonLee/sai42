package a509.sai42.notice.query;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.notice.query.NoticeAttachmentViewService.Content;
import a509.sai42.notice.query.NoticeOriginalAccessService.OriginalAccess;

/**
 * 공고 원문 접근(ORG-001). 다운로드 URL은 짧게 만료되므로 화면은 누를 때마다 다시 부른다.
 */
@RestController
class NoticeOriginalAccessController {

	static final String PATH = "/api/v1/notices/{noticeId}/original-access";
	static final String CONTENT = "/api/v1/notices/{noticeId}/attachments/{documentId}/content";

	private final NoticeOriginalAccessService service;
	private final NoticeAttachmentViewService views;

	NoticeOriginalAccessController(NoticeOriginalAccessService service, NoticeAttachmentViewService views) {
		this.service = service;
		this.views = views;
	}

	@GetMapping(PATH)
	ApiResponse<OriginalAccess> get(@CurrentUser UUID userId, @PathVariable UUID noticeId) {
		return ApiResponse.ok(service.get(userId, noticeId));
	}

	/**
	 * 첨부 원본 보기(기업 문서 6.12A와 같은 계약). 화면 표시용(inline), 브라우저·프록시에 남기지 않는다(no-store).
	 * FE는 Authorization 헤더로 받아 화면에 띄운다(fetch → blob). 볼 수 없으면 409 DOCUMENT_VIEW_NOT_AVAILABLE(details.viewStatus).
	 */
	@GetMapping(CONTENT)
	ResponseEntity<InputStreamResource> content(@CurrentUser UUID userId, @PathVariable UUID noticeId,
		@PathVariable UUID documentId) {
		Content content = views.open(userId, noticeId, documentId);
		return ResponseEntity.ok()
			.contentType(MediaType.parseMediaType(content.mediaType()))
			.header(HttpHeaders.CONTENT_DISPOSITION,
				ContentDisposition.inline().filename(content.fileName(), StandardCharsets.UTF_8).build().toString())
			.cacheControl(CacheControl.noStore())
			.header("X-Content-Type-Options", "nosniff")
			.header("X-Document-Preview", content.converted() ? "converted" : "original")
			.body(new InputStreamResource(content.stream()));
	}
}
