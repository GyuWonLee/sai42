package a509.sai42.auth.signup;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.auth.EmailAddresses;
import a509.sai42.auth.MembershipView;
import a509.sai42.auth.session.RefreshCookies;
import a509.sai42.auth.session.SessionTokenService.SessionTokens;
import a509.sai42.auth.signup.SignupService.SignupCommand;
import a509.sai42.auth.signup.SignupService.SignupOutcome;
import a509.sai42.common.idempotency.IdempotencyExecutor;
import a509.sai42.common.idempotency.IdempotencyScope;
import a509.sai42.common.idempotency.RequestHasher;
import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.ApiWarning;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.ConnectionStatus;
import a509.sai42.company.api.ServiceRole;
import a509.sai42.company.onboarding.CompanyOnboardingService.OnboardingResult;
import a509.sai42.company.profile.sync.ProfileSyncService.ProfileSyncSummary;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 회원가입(API 명세 6.2). 로그인 없이 호출하며(SecurityConfig 공개 경로) Idempotency-Key가 필수다.
 * 가입 전이라 멱등 범위의 호출 주체는 이메일 인증 challengeId다.
 */
@RestController
class SignupController {

	static final String PATH = "/api/v1/auth/signup";

	static final String AUTO_LOGIN_FAILED = "AUTO_LOGIN_FAILED";

	private final SignupService signupService;
	private final IdempotencyExecutor idempotencyExecutor;
	private final RefreshCookies refreshCookies;

	SignupController(SignupService signupService, IdempotencyExecutor idempotencyExecutor,
		RefreshCookies refreshCookies) {
		this.signupService = signupService;
		this.idempotencyExecutor = idempotencyExecutor;
		this.refreshCookies = refreshCookies;
	}

	/**
	 * 가입 커밋 후 자동 로그인한다. 세션 생성만 실패하면 가입은 성공으로 두고 201 + AUTO_LOGIN_FAILED(토큰 없음).
	 * 같은 Idempotency-Key 재요청은 계정을 다시 만들지 않고 세션 생성을 다시 시도한다.
	 */
	@PostMapping(PATH)
	@ResponseStatus(HttpStatus.CREATED)
	ApiResponse<SignupResponse> signUp(@RequestHeader(value = IdempotencyScope.HEADER, required = false) String key,
		@Valid @RequestBody SignupRequest request, HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
		SignupCommand command = request.toCommand(httpRequest.getRemoteAddr());
		IdempotencyScope scope = IdempotencyScope.of(command.challengeId(), "POST", httpRequest.getRequestURI(), key);
		SignupOutcome outcome = idempotencyExecutor.execute(scope, requestHash(command),
			claim -> signupService.signUp(claim, command),
			replay -> signupService.replay(replay.resourceId()));

		Optional<SessionTokens> tokens = signupService.autoLogin(outcome.userId());
		tokens.ifPresent(issued -> refreshCookies.write(httpResponse, issued.refreshToken(), issued.sessionExpiresAt()));
		List<ApiWarning> warnings = tokens.isPresent() ? List.of()
			: List.of(new ApiWarning(AUTO_LOGIN_FAILED, "가입은 완료되었습니다. 로그인해 주세요."));
		return ApiResponse.ok(SignupResponse.from(outcome, tokens.orElse(null)), warnings);
	}

	// 비밀번호·인증 증명은 해시에 넣지 않는다(멱등 키 테이블에 비밀값에서 나온 값을 남기지 않음).
	// 약관 동의가 없으면 칸을 넣지 않아 동의 칸이 생기기 전의 해시와 같다(배포 전 요청을 같은 키로 다시 보내도 409가 아님).
	private static String requestHash(SignupCommand command) {
		List<String> interests = command.interestIndustries() == null ? List.of()
			: command.interestIndustries().stream().distinct().sorted().toList();
		RequestHasher hasher = RequestHasher.builder()
			.add("email", EmailAddresses.normalize(command.email()))
			.add("name", command.name())
			.add("businessRegistrationNo", command.businessRegistrationNo())
			.add("companyName", command.companyName())
			.add("interestIndustries", interests);
		if (!command.agreedPolicyDocumentVersionIds().isEmpty()) {
			hasher.add("agreedPolicyDocumentVersionIds",
				command.agreedPolicyDocumentVersionIds().stream().map(UUID::toString).sorted().toList());
		}
		return hasher.build();
	}

	/**
	 * @param businessRegistrationNumber 숫자 10자리. 하이픈(123-45-67890)은 빼고 처리한다
	 * @param password                   정책 검사는 서비스에서 한다(위반 시 422 PASSWORD_POLICY_VIOLATION)
	 * @param agreedPolicyDocumentVersionIds 동의한 약관 버전(6.23 목록의 ID). 검사는 서비스에서 한다
	 */
	record SignupRequest(
		@NotBlank @Email @Size(max = 254) String email,
		@NotNull @Size(max = 64) String password,
		@NotBlank @Size(max = 50) String name,
		@NotNull UUID challengeId,
		@NotBlank @Size(max = 128) String emailVerificationProof,
		@NotBlank @Pattern(regexp = "^[0-9]{3}-?[0-9]{2}-?[0-9]{5}$", message = "사업자등록번호는 숫자 10자리입니다.")
		String businessRegistrationNumber,
		@NotBlank @Size(max = 100) String companyName,
		@Size(max = 20) List<@NotBlank @Size(max = 50) String> interestIndustries,
		@Size(max = 10) List<@NotNull UUID> agreedPolicyDocumentVersionIds) {

		SignupCommand toCommand(String clientIp) {
			return new SignupCommand(email, password, name.strip(), challengeId, emailVerificationProof,
				businessRegistrationNumber.replace("-", ""), companyName.strip(), interestIndustries,
				agreedPolicyDocumentVersionIds == null ? List.of()
					: agreedPolicyDocumentVersionIds.stream().distinct().toList(), clientIp);
		}
	}

	/**
	 * @param autoVerification 홈페이지 자동 확인 결과. 관리자가 있는 기업 가입이라 조회하지 않았으면 null
	 * @param profileSync      새 기업 가입의 프로필 최초 수집 요청(syncId·jobStatus). 기존 기업 가입이거나 켜진 출처가 없으면 null
	 * @param accessToken      가입 직후 자동 로그인 토큰. 세션 생성에 실패했으면 null(경고 AUTO_LOGIN_FAILED)
	 */
	record SignupResponse(UUID userId, UUID companyId, boolean companyCreated, MembershipView membership,
						  AutoVerification autoVerification, UUID affiliationVerificationId, UUID joinRequestId,
						  ProfileSyncSummary profileSync, String nextAction, String accessToken,
						  Instant accessTokenExpiresAt) {

		static SignupResponse from(SignupOutcome outcome, SessionTokens tokens) {
			OnboardingResult result = outcome.onboarding();
			AutoVerification auto = result.autoResultReason() == null ? null
				: new AutoVerification(result.autoVerified() ? "PASSED" : "FAILED", result.autoResultReason());
			return new SignupResponse(outcome.userId(), result.companyId(), result.companyCreated(),
				MembershipView.of(ServiceRole.USER, result.companyRole(), result.connectionStatus(),
					result.domainVerified()), auto, result.affiliationVerificationId(), result.joinRequestId(),
				outcome.profileSync(), nextAction(result), tokens == null ? null : tokens.accessToken().value(),
				tokens == null ? null : tokens.accessToken().expiresAt());
		}

		private static String nextAction(OnboardingResult result) {
			if (result.companyRole() == CompanyRole.ADMIN_CANDIDATE) {
				return "SUBMIT_AFFILIATION_DOCUMENTS";
			}
			if (result.connectionStatus() == ConnectionStatus.JOIN_APPROVAL_PENDING) {
				return "WAIT_FOR_JOIN_APPROVAL";
			}
			return "START_SERVICE";
		}
	}

	record AutoVerification(String result, String reason) {
	}
}
