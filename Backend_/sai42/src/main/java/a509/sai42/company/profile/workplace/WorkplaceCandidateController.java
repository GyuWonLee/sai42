package a509.sai42.company.profile.workplace;

import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.ApiWarning;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.profile.workplace.WorkplaceCandidateService.Decided;
import a509.sai42.company.profile.workplace.WorkplaceCandidateService.Decision;
import a509.sai42.company.profile.workplace.WorkplaceCandidateService.WorkplaceCandidate;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/**
 * 국민연금 사업장 후보 확인. 기업 연결 회원·관리자만(관리자 후보·승인 대기는 403).
 */
@RestController
class WorkplaceCandidateController {

	static final String PATH = "/api/v1/companies/{companyId}/workplace-candidates";
	static final ApiWarning REANALYSIS_PENDING = new ApiWarning("REANALYSIS_PENDING",
		"확인한 사업장으로 분석을 다시 하고 있습니다. 잠시 후 결과가 바뀔 수 있습니다.");

	private final WorkplaceCandidateService workplaces;

	WorkplaceCandidateController(WorkplaceCandidateService workplaces) {
		this.workplaces = workplaces;
	}

	@GetMapping(PATH)
	ApiResponse<List<WorkplaceCandidate>> list(@CurrentUser UUID userId, @PathVariable UUID companyId) {
		return ApiResponse.ok(workplaces.list(userId, companyId));
	}

	/**
	 * 승인(APPROVED)·거절(REJECTED). 승인은 국민연금을 다시 조회하므로 실패하면 502 EXTERNAL_API_UNAVAILABLE.
	 */
	@PutMapping(PATH + "/{candidateId}")
	ApiResponse<Decided> decide(@CurrentUser UUID userId, @PathVariable UUID companyId, @PathVariable UUID candidateId,
		@Valid @RequestBody DecisionRequest request) {
		Decided decided = workplaces.decide(userId, companyId, candidateId, request.decision());
		return ApiResponse.ok(decided,
			decided.dispatchRequestId() == null ? List.of() : List.of(REANALYSIS_PENDING));
	}

	record DecisionRequest(@NotNull Decision decision) {
	}
}
