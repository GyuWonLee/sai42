package a509.sai42.company.affiliation;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 관리자 이의제기 신청(API 명세 6.18). 서류 제출·조회·철회는 6.6 경로(`/affiliation-verifications/{id}`)를 쓴다.
 */
@RestController
class AdminClaimController {

	private final AdminClaimService claims;

	AdminClaimController(AdminClaimService claims) {
		this.claims = claims;
	}

	@PostMapping("/api/v1/companies/{companyId}/admin-claims")
	ResponseEntity<ApiResponse<AffiliationVerificationView>> apply(@CurrentUser UUID userId,
		@PathVariable UUID companyId, @Valid @RequestBody ClaimRequest request) {
		return ResponseEntity.status(HttpStatus.CREATED)
			.body(ApiResponse.ok(claims.apply(userId, companyId, request.reason())));
	}

	/**
	 * @param reason 관리자 권한을 다투는 사유(공백만은 안 됨, 500자 이하)
	 */
	record ClaimRequest(@NotBlank @Size(max = 500) String reason) {
	}
}
