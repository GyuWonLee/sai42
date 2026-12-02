package a509.sai42.company.affiliation.operator;

import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.affiliation.AffiliationEnums.SubmittedDocumentType;
import a509.sai42.company.affiliation.operator.AdminClaimAcceptanceService.PreviousAdminAction;
import a509.sai42.company.affiliation.operator.OperatorAffiliationDecisionService.ClaimDecision;
import a509.sai42.company.affiliation.operator.OperatorAffiliationQueryService.Detail;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * 운영자 관리자 이의제기 처리(API 명세 6.18, OPS-003). 목록·상세·서류 원본 보기는 소속 확인과 같은 경로
 * (`/operator/affiliation-verifications`, requestType=ADMIN_CLAIM)를 쓴다. 서비스 운영자만.
 */
@RestController
class OperatorAdminClaimController {

	private final OperatorAffiliationDecisionService decisions;
	private final AdminClaimAcceptanceService acceptances;

	OperatorAdminClaimController(OperatorAffiliationDecisionService decisions,
		AdminClaimAcceptanceService acceptances) {
		this.decisions = decisions;
		this.acceptances = acceptances;
	}

	/**
	 * 인정·반려·재제출 요청. version은 상세에서 받은 값이며, 그사이 바뀌었으면 412다.
	 */
	@PatchMapping("/api/v1/operator/admin-claims/{claimId}")
	ApiResponse<Detail> decide(@CurrentUser UUID userId, @PathVariable UUID claimId,
		@Valid @RequestBody DecisionRequest request) {
		String reason = request.reason().strip();
		if (request.decision() == ClaimDecision.ACCEPT) {
			return ApiResponse.ok(acceptances.accept(userId, claimId, request.previousAdminAction(), reason,
				request.version()));
		}
		return ApiResponse.ok(decisions.decideAdminClaim(userId, claimId, request.decision(), reason,
			request.requiredDocumentTypes() == null ? List.of() : request.requiredDocumentTypes(), request.version()));
	}

	/**
	 * @param reason                처리 사유(필수, 500자 이하)
	 * @param previousAdminAction   인정이면 필수(KEEP_AS_MEMBER·DISCONNECT)
	 * @param requiredDocumentTypes 재제출 요청이면 1개 이상(BUSINESS_LICENSE·EMPLOYMENT_EVIDENCE)
	 */
	record DecisionRequest(@NotNull ClaimDecision decision, @NotBlank @Size(max = 500) String reason,
						   PreviousAdminAction previousAdminAction, List<SubmittedDocumentType> requiredDocumentTypes,
						   @NotNull @PositiveOrZero Long version) {

		@AssertTrue(message = "인정은 기존 관리자 처리(KEEP_AS_MEMBER·DISCONNECT)를 골라 주세요.")
		boolean isPreviousAdminAction() {
			return decision != ClaimDecision.ACCEPT || previousAdminAction != null;
		}

		@AssertTrue(message = "재제출 요청은 다시 낼 서류 종류를 하나 이상 골라 주세요.")
		boolean isRequiredDocumentTypes() {
			return decision != ClaimDecision.REQUEST_RESUBMISSION
				|| requiredDocumentTypes != null && !requiredDocumentTypes.isEmpty();
		}
	}
}
