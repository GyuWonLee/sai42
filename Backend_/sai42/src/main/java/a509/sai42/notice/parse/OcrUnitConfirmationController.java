package a509.sai42.notice.parse;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;

/** 운영자 OCR 미검증 쪽 조회·확인. {@code sai42.notice.parse.ocr-confirmation.enabled=false}(기본)면 503. */
@RestController
class OcrUnitConfirmationController {

	static final String PATH = "/api/v1/operator/notice-documents/{documentId}/ocr-units";

	private final OcrUnitConfirmationService service;

	OcrUnitConfirmationController(OcrUnitConfirmationService service) {
		this.service = service;
	}

	@GetMapping(PATH)
	ApiResponse<OcrUnitConfirmationService.Overview> overview(@CurrentUser UUID userId, @PathVariable UUID documentId) {
		return ApiResponse.ok(service.overview(userId, documentId));
	}

	@PostMapping(PATH + "/confirmations")
	ApiResponse<OcrUnitConfirmationService.Result> confirm(@CurrentUser UUID userId, @PathVariable UUID documentId,
		@RequestBody OcrUnitConfirmationService.Request request) {
		return ApiResponse.ok(service.confirm(userId, documentId, request));
	}
}
