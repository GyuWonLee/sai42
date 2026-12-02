package a509.sai42.company.membership;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.membership.JoinRequestService.Decision;
import a509.sai42.company.membership.JoinRequestService.JoinRequestView;
import a509.sai42.company.membership.JoinRequestService.Rerequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * 기업 관리자의 가입 요청 목록·처리(API 명세 6.5).
 */
@RestController
class JoinRequestController {

	static final String PATH = "/api/v1/companies/{companyId}/join-requests";

	private final JoinRequestService joinRequestService;

	JoinRequestController(JoinRequestService joinRequestService) {
		this.joinRequestService = joinRequestService;
	}

	/**
	 * @param status 기본 PENDING
	 * @param size   기본 20, 최대 100
	 */
	@GetMapping(PATH)
	ApiResponse<CursorPage<JoinRequestView>> list(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@RequestParam(defaultValue = "PENDING") JoinRequestStatus status,
		@RequestParam(required = false) @Size(max = 200) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(joinRequestService.list(userId, companyId, status, cursor, size));
	}

	/**
	 * 승인·반려. version은 목록에서 받은 값이며, 같은 요청을 두 번 처리하면 두 번째는 412다(멱등 키 대신 낙관적 잠금).
	 */
	@PatchMapping(PATH + "/{requestId}")
	ApiResponse<JoinRequestView> decide(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID requestId, @Valid @RequestBody DecisionRequest request) {
		return ApiResponse.ok(joinRequestService.decide(userId, companyId, requestId, request.decision(),
			request.reason() == null ? null : request.reason().strip(), request.version()));
	}

	/**
	 * 반려·취소 후 같은 기업에 재요청(API 명세 6.4). 새로 만들면 201, 이미 대기 중이면 기존 요청 200.
	 */
	@PostMapping(PATH)
	ResponseEntity<ApiResponse<JoinRequestView>> rerequest(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@Valid @RequestBody(required = false) MessageRequest request) {
		String message = request == null || request.message() == null || request.message().isBlank() ? null
			: request.message().strip();
		Rerequest result = joinRequestService.rerequest(userId, companyId, message);
		return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
			.body(ApiResponse.ok(result.request()));
	}

	/**
	 * @param message 관리자에게 남기는 메모(선택, 500자 이하)
	 */
	record MessageRequest(@Size(max = 500) String message) {
	}

	/**
	 * 요청자 본인의 대기 요청 취소(API 명세 6.4).
	 */
	@DeleteMapping(PATH + "/{requestId}")
	ApiResponse<JoinRequestView> cancel(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@PathVariable UUID requestId) {
		return ApiResponse.ok(joinRequestService.cancel(userId, companyId, requestId));
	}

	/**
	 * @param reason 반려 사유(REJECT면 필수, 500자 이하). APPROVE면 무시한다
	 */
	record DecisionRequest(@NotNull Decision decision, @Size(max = 500) String reason,
						   @NotNull @PositiveOrZero Long version) {

		@AssertTrue(message = "반려 사유를 입력해 주세요.")
		boolean isReason() {
			return decision != Decision.REJECT || (reason != null && !reason.isBlank());
		}
	}
}
