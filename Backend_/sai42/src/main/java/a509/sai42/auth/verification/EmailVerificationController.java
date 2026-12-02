package a509.sai42.auth.verification;

import java.time.Instant;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonInclude;

import a509.sai42.auth.AuthRateLimits;
import a509.sai42.auth.verification.EmailVerificationService.IssuedCode;
import a509.sai42.auth.verification.EmailVerificationService.VerifiedProof;
import a509.sai42.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 가입 이메일 인증(API 명세 6.1). 로그인 없이 호출한다(SecurityConfig 공개 경로).
 * 호출 제한(발송: 이메일당 KST 일 10회·IP당 1시간 30회, 확인: 이메일당 10분 20회·IP당 10분 100회)은 서비스 호출 전에 센다.
 */
@RestController
@RequestMapping("/api/v1/auth/email-verifications")
class EmailVerificationController {

	private final EmailVerificationService service;
	private final AuthRateLimits rateLimits;

	EmailVerificationController(EmailVerificationService service, AuthRateLimits rateLimits) {
		this.service = service;
		this.rateLimits = rateLimits;
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	ApiResponse<IssueResponse> issue(@Valid @RequestBody EmailRequest request, HttpServletRequest httpRequest) {
		rateLimits.checkEmailSend(request.email(), httpRequest.getRemoteAddr());
		return ApiResponse.ok(IssueResponse.from(service.issue(request.email())));
	}

	@PostMapping("/{challengeId}/resends")
	@ResponseStatus(HttpStatus.CREATED)
	ApiResponse<IssueResponse> resend(@PathVariable UUID challengeId, @Valid @RequestBody EmailRequest request,
		HttpServletRequest httpRequest) {
		rateLimits.checkEmailSend(request.email(), httpRequest.getRemoteAddr());
		return ApiResponse.ok(IssueResponse.from(service.resend(challengeId, request.email())));
	}

	@PostMapping("/{challengeId}/confirmations")
	ApiResponse<ConfirmResponse> confirm(@PathVariable UUID challengeId, @Valid @RequestBody ConfirmRequest request,
		HttpServletRequest httpRequest) {
		rateLimits.checkEmailVerify(request.email(), httpRequest.getRemoteAddr());
		VerifiedProof proof = service.confirm(challengeId, request.email(), request.code());
		return ApiResponse.ok(new ConfirmResponse(proof.emailVerificationProof(), proof.proofExpiresAt()));
	}

	record EmailRequest(@NotBlank @Email @Size(max = 254) String email) {
	}

	record ConfirmRequest(@NotBlank @Email @Size(max = 254) String email,
						  @NotBlank @Pattern(regexp = "^[0-9]{6}$", message = "인증 코드는 숫자 6자리입니다.") String code) {
	}

	/**
	 * @param devCode local·test에서만 담는다(메일 대신 화면에 표시하는 개발·시험용 코드)
	 */
	record IssueResponse(UUID challengeId, Instant codeExpiresAt, Instant resendAvailableAt,
						 @JsonInclude(JsonInclude.Include.NON_NULL) String devCode) {

		static IssueResponse from(IssuedCode issued) {
			return new IssueResponse(issued.challengeId(), issued.codeExpiresAt(), issued.resendAvailableAt(),
				issued.devCode());
		}
	}

	record ConfirmResponse(String emailVerificationProof, Instant proofExpiresAt) {
	}
}
