package a509.sai42.company.profile.supplement;

import java.util.List;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.ApiWarning;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.profile.supplement.CollectedItemExclusionService.ExcludeCommand;
import a509.sai42.company.profile.supplement.CollectedItemExclusionService.ExcludedItem;
import a509.sai42.company.profile.supplement.CollectedItemExclusionService.Outcome;
import a509.sai42.company.profile.supplement.CollectedItemExclusionService.TargetType;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import tools.jackson.databind.JsonNode;

/**
 * 자동 수집 항목 삭제. 연결 회원이면 누구나. 새로 지우면 201, 이미 지운 항목이면 그 기록으로 200이다.
 */
@RestController
class CollectedItemExclusionController {

	static final String PATH = "/api/v1/companies/{companyId}/collected-item-exclusions";
	// 재분석 요청이 나갔고 결과 반영을 기다리는 중(API 명세 3.5)
	static final ApiWarning REANALYSIS_PENDING = new ApiWarning("REANALYSIS_PENDING",
		"지운 정보를 빼고 분석을 다시 하고 있습니다. 잠시 후 결과가 바뀔 수 있습니다.");

	private final CollectedItemExclusionService exclusions;

	CollectedItemExclusionController(CollectedItemExclusionService exclusions) {
		this.exclusions = exclusions;
	}

	@PostMapping(PATH)
	ResponseEntity<ApiResponse<ExcludedItem>> exclude(@CurrentUser UUID userId, @PathVariable UUID companyId,
		@Valid @RequestBody ExcludeRequest request) {
		Outcome outcome = exclusions.exclude(userId, companyId, request.toCommand());
		return ResponseEntity.status(outcome.created() ? HttpStatus.CREATED : HttpStatus.OK)
			.body(ApiResponse.ok(outcome.item(),
				outcome.item().dispatchRequestId() == null ? List.of() : List.of(REANALYSIS_PENDING)));
	}

	/**
	 * @param targetKey 수행 이력 recordId 또는 특허 출원번호
	 * @param field     PROFILE_VALUE일 때 항목 키(branchRegions)
	 * @param scope     PROFILE_VALUE일 때 범위(조회 응답 그대로)
	 */
	record ExcludeRequest(@NotNull TargetType targetType, @Size(max = 100) String targetKey,
						  @Size(max = 50) String field, JsonNode scope) {

		ExcludeCommand toCommand() {
			return new ExcludeCommand(targetType, targetKey, field, scope);
		}
	}
}
