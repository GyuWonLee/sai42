package a509.sai42.company.profile.supplement;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.idempotency.IdempotencyExecutor;
import a509.sai42.common.idempotency.IdempotencyScope;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.ApiWarning;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.profile.supplement.ProfileItemService.CreateCommand;
import a509.sai42.company.profile.supplement.ProfileItemService.DeletedItem;
import a509.sai42.company.profile.supplement.ProfileItemService.ProfileItem;
import a509.sai42.company.profile.supplement.ProfileItemService.UpdateCommand;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

/**
 * 기업 정보 직접 보완(API 명세 6.11). Idempotency-Key는 선택이다(보내면 같은 키 재요청에 새 항목을 만들지 않음).
 */
@RestController
class ProfileItemController {

	static final String PATH = "/api/v1/companies/{companyId}/profile-items";
	// 재분석 요청이 나갔고 결과 반영을 기다리는 중(API 명세 3.5)
	static final ApiWarning REANALYSIS_PENDING = new ApiWarning("REANALYSIS_PENDING",
		"입력한 정보로 분석을 다시 하고 있습니다. 잠시 후 결과가 바뀔 수 있습니다.");

	private final ProfileItemService items;
	private final IdempotencyExecutor idempotency;

	ProfileItemController(ProfileItemService items, IdempotencyExecutor idempotency) {
		this.items = items;
		this.idempotency = idempotency;
	}

	@PostMapping(PATH)
	ResponseEntity<ApiResponse<ProfileItem>> create(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@RequestHeader(value = IdempotencyScope.HEADER, required = false) String key,
		@Valid @RequestBody CreateRequest request, HttpServletRequest httpRequest) {
		CreateCommand command = request.toCommand();
		ProfileItem item = key == null ? items.create(null, userId, companyId, command)
			: idempotency.execute(IdempotencyScope.of(userId, "POST", httpRequest.getRequestURI(), key),
				RequestHasher.builder().add("body", request).build(),
				claim -> items.create(claim, userId, companyId, command),
				replay -> items.replay(userId, companyId, replay.resourceId()));
		return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(item,
			item.dispatchRequestId() == null ? List.of() : List.of(REANALYSIS_PENDING)));
	}

	/**
	 * 연결 회원이면 누구나. 같은 항목 ID에 버전을 올린 새 기록을 만든다(범위는 바꾸지 않음).
	 */
	@PatchMapping(PATH + "/{itemId}")
	ApiResponse<ProfileItem> update(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID itemId,
		@Valid @RequestBody UpdateRequest request) {
		ProfileItem item = items.update(userId, companyId, itemId, request.toCommand());
		return ApiResponse.ok(item, item.dispatchRequestId() == null ? List.of() : List.of(REANALYSIS_PENDING));
	}

	/**
	 * 연결 회원이면 누구나. 그 항목을 근거로 쓴 분석을 먼저 무효화하고(10.2) 삭제 기록을 남긴다.
	 *
	 * @param itemVersion 지우려는 최신 버전. 다르면 412 VERSION_CONFLICT
	 */
	@DeleteMapping(PATH + "/{itemId}")
	ApiResponse<DeletedItem> delete(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID itemId,
		@RequestParam long itemVersion) {
		DeletedItem item = items.delete(userId, companyId, itemId, itemVersion);
		return ApiResponse.ok(item, item.dispatchRequestId() == null ? List.of() : List.of(REANALYSIS_PENDING));
	}

	/**
	 * @param itemVersion 고치려는 최신 버전. 다르면 412 VERSION_CONFLICT
	 */
	record UpdateRequest(@NotNull Long itemVersion, JsonNode value, Boolean confirmConflict,
						 UUID acknowledgedObservationId) {

		UpdateCommand toCommand() {
			return new UpdateCommand(itemVersion, value, Boolean.TRUE.equals(confirmConflict), acknowledgedObservationId);
		}
	}

	/**
	 * @param category                  선택. 보내면 항목의 분류와 같아야 한다
	 * @param scope                     범위(항목마다 정해진 키). 범위가 없는 항목은 생략
	 * @param confirmConflict           공공 값과 다른 값을 회원이 확인했으면 true
	 * @param acknowledgedObservationId 409 SOURCE_CONFLICT 응답 details.observationId
	 */
	record CreateRequest(@NotBlank @Size(max = 50) String field, @Size(max = 30) String category, JsonNode scope,
						 JsonNode value, Boolean confirmConflict, UUID acknowledgedObservationId) {

		CreateCommand toCommand() {
			return new CreateCommand(field, category, scope, value, Boolean.TRUE.equals(confirmConflict),
				acknowledgedObservationId);
		}
	}
}
