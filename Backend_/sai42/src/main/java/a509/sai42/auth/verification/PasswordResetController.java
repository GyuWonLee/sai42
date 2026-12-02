package a509.sai42.auth.verification;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.auth.AuthRateLimits;
import a509.sai42.auth.verification.EmailVerificationController.EmailRequest;
import a509.sai42.auth.verification.EmailVerificationController.IssueResponse;
import a509.sai42.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 로그인 전 비밀번호 재설정(API 명세 6.19B). 로그인 없이 호출한다(SecurityConfig 공개 경로).
 * 호출 제한은 가입 인증과 같은 한도를 따로 센다(발송: 이메일당 KST 일 10회·IP당 1시간 30회, 완료: 이메일당 10분 20회·IP당
 * 10분 100회).
 */
@RestController
@RequestMapping("/api/v1/auth/password-resets")
class PasswordResetController {

	private final PasswordResetService service;
	private final AuthRateLimits rateLimits;

	PasswordResetController(PasswordResetService service, AuthRateLimits rateLimits) {
		this.service = service;
		this.rateLimits = rateLimits;
	}

	@PostMapping
	@ResponseStatus(HttpStatus.CREATED)
	ApiResponse<IssueResponse> request(@Valid @RequestBody EmailRequest request, HttpServletRequest httpRequest) {
		rateLimits.checkPasswordResetSend(request.email(), httpRequest.getRemoteAddr());
		return ApiResponse.ok(IssueResponse.from(service.request(request.email())));
	}

	@PostMapping("/{challengeId}/resends")
	@ResponseStatus(HttpStatus.CREATED)
	ApiResponse<IssueResponse> resend(@PathVariable UUID challengeId, @Valid @RequestBody EmailRequest request,
		HttpServletRequest httpRequest) {
		rateLimits.checkPasswordResetSend(request.email(), httpRequest.getRemoteAddr());
		return ApiResponse.ok(IssueResponse.from(service.resend(challengeId, request.email())));
	}

	@PostMapping("/{challengeId}/completions")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void complete(@PathVariable UUID challengeId, @Valid @RequestBody CompleteRequest request,
		HttpServletRequest httpRequest) {
		rateLimits.checkPasswordResetVerify(request.email(), httpRequest.getRemoteAddr());
		service.complete(challengeId, request.email(), request.code(), request.newPassword());
	}

	/**
	 * @param newPassword 72바이트(BCrypt 한계)를 넘지 않게 로그인과 같은 길이로 제한한다. 정책은 서비스에서 검사한다
	 */
	record CompleteRequest(@NotBlank @Email @Size(max = 254) String email,
						   @NotBlank @Pattern(regexp = "^[0-9]{6}$", message = "인증 코드는 숫자 6자리입니다.") String code,
						   @NotNull @Size(max = 64) String newPassword) {
	}
}
