package a509.sai42.notice.preparation;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.notice.preparation.PreparationViews.AddItemRequest;
import a509.sai42.notice.preparation.PreparationViews.AssignedItem;
import a509.sai42.notice.preparation.PreparationViews.Deleted;
import a509.sai42.notice.preparation.PreparationViews.Detail;
import a509.sai42.notice.preparation.PreparationViews.ItemChanged;
import a509.sai42.notice.preparation.PreparationViews.ReconfirmRequest;
import a509.sai42.notice.preparation.PreparationViews.StartRequest;
import a509.sai42.notice.preparation.PreparationViews.Started;
import a509.sai42.notice.preparation.PreparationViews.Summary;
import a509.sai42.notice.preparation.PreparationViews.UpdateItemRequest;
import a509.sai42.notice.preparation.PreparationViews.VerificationRequest;
import a509.sai42.notice.preparation.PreparationViews.Verified;

/**
 * 기업 공용 준비·체크리스트(API 5.2 PRE-001~008).
 */
@RestController
class PreparationController {

	static final String BASE = "/api/v1/companies/{companyId}/preparations";
	static final String ONE = BASE + "/{preparationId}";
	static final String ITEM = ONE + "/items/{itemId}";

	private final PreparationService service;

	PreparationController(PreparationService service) {
		this.service = service;
	}

	@PostMapping(BASE)
	ResponseEntity<ApiResponse<Started>> start(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@RequestBody(required = false) StartRequest request) {
		Started started = service.start(userId, companyId, request == null ? null : request.noticeId());
		return ResponseEntity.status(started.created() ? HttpStatus.CREATED : HttpStatus.OK).body(ApiResponse.ok(started));
	}

	@GetMapping(BASE)
	ApiResponse<List<Summary>> list(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@RequestParam(required = false) String status) {
		return ApiResponse.ok(service.list(userId, companyId, status));
	}

	/** 내 담당 항목(체크리스트 담당자). */
	@GetMapping(BASE + "/assigned-items")
	ApiResponse<List<AssignedItem>> assignedToMe(@CurrentUser UUID userId, @PathVariable UUID companyId) {
		return ApiResponse.ok(service.assignedToMe(userId, companyId));
	}

	@GetMapping(ONE)
	ApiResponse<Detail> detail(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID preparationId) {
		return ApiResponse.ok(service.detail(userId, companyId, preparationId));
	}

	@PostMapping(ONE + "/items")
	@org.springframework.web.bind.annotation.ResponseStatus(HttpStatus.CREATED)
	ApiResponse<ItemChanged> addItem(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID preparationId, @RequestBody AddItemRequest request) {
		return ApiResponse.ok(service.addItem(userId, companyId, preparationId, request));
	}

	@PatchMapping(ITEM)
	ApiResponse<ItemChanged> updateItem(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID preparationId, @PathVariable UUID itemId, @RequestBody UpdateItemRequest request) {
		return ApiResponse.ok(service.updateItem(userId, companyId, preparationId, itemId, request));
	}

	@DeleteMapping(ITEM)
	ApiResponse<Summary> deleteItem(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID preparationId, @PathVariable UUID itemId) {
		return ApiResponse.ok(service.deleteItem(userId, companyId, preparationId, itemId));
	}

	@PostMapping(ITEM + "/reconfirmation")
	ApiResponse<ItemChanged> reconfirm(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID preparationId, @PathVariable UUID itemId, @RequestBody ReconfirmRequest request) {
		return ApiResponse.ok(service.reconfirm(userId, companyId, preparationId, itemId, request));
	}

	@PostMapping(ONE + "/submission-verifications")
	ApiResponse<Verified> verify(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID preparationId, @RequestBody VerificationRequest request) {
		return ApiResponse.ok(service.verify(userId, companyId, preparationId, request));
	}

	/** PRE-003B: 보관 자료 자동 연결 제안을 만든다(PROPOSED). 확정·거절은 아래 연결·해제 API. */
	@PostMapping(ONE + "/document-suggestions")
	ApiResponse<java.util.List<PreparationViews.DocumentSuggestion>> suggestDocuments(@CurrentUser UUID userId,
		@PathVariable UUID companyId, @PathVariable UUID preparationId) {
		return ApiResponse.ok(service.suggestDocuments(userId, companyId, preparationId));
	}

	@PutMapping(ITEM + "/documents/{documentId}")
	ApiResponse<ItemChanged> linkDocument(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID preparationId, @PathVariable UUID itemId, @PathVariable UUID documentId) {
		return ApiResponse.ok(service.linkDocument(userId, companyId, preparationId, itemId, documentId));
	}

	@DeleteMapping(ITEM + "/documents/{documentId}")
	ApiResponse<ItemChanged> unlinkDocument(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID preparationId, @PathVariable UUID itemId, @PathVariable UUID documentId) {
		return ApiResponse.ok(service.unlinkDocument(userId, companyId, preparationId, itemId, documentId));
	}

	@PostMapping(ONE + "/stop")
	ApiResponse<Summary> stop(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID preparationId) {
		return ApiResponse.ok(service.stop(userId, companyId, preparationId));
	}

	/** 준비 삭제(11-16): 이 공고의 준비와 하위 기록(항목·이력·문서 연결·검증)을 지운다. 같은 공고로 다시 시작할 수 있다. */
	@DeleteMapping(ONE)
	ApiResponse<Deleted> delete(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID preparationId) {
		return ApiResponse.ok(service.delete(userId, companyId, preparationId));
	}

	@PostMapping(ONE + "/resume")
	ApiResponse<Summary> resume(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID preparationId) {
		return ApiResponse.ok(service.resume(userId, companyId, preparationId));
	}
}
