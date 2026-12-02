package a509.sai42.auth.signup;

import java.util.UUID;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.auth.signup.BusinessLookupService.BusinessLookup;
import a509.sai42.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * 가입 전 사업자 확인(API 명세 6.3). 로그인 없이 호출하며(SecurityConfig 공개 경로) 상태를 바꾸지 않아 멱등 키가 없다.
 */
@RestController
class BusinessLookupController {

	static final String PATH = "/api/v1/auth/business-lookups";

	private final BusinessLookupService businessLookupService;

	BusinessLookupController(BusinessLookupService businessLookupService) {
		this.businessLookupService = businessLookupService;
	}

	@PostMapping(PATH)
	ApiResponse<BusinessLookup> lookup(@Valid @RequestBody BusinessLookupRequest request,
		HttpServletRequest httpRequest) {
		return ApiResponse.ok(businessLookupService.lookup(request.challengeId(), request.email(),
			request.emailVerificationProof(), request.businessRegistrationNumber().replace("-", ""),
			request.companyName(), httpRequest.getRemoteAddr()));
	}

	/**
	 * @param businessRegistrationNumber 숫자 10자리. 하이픈(123-45-67890)은 빼고 처리한다
	 * @param companyName                가입 폼과 같은 값. 저장된 기업명·공식 상호와 다르면 422
	 * @param email                      6.1에서 인증한 이메일. challenge와 같아야 하며 홈페이지 도메인 비교에 쓴다
	 */
	record BusinessLookupRequest(
		@NotBlank @Pattern(regexp = "^[0-9]{3}-?[0-9]{2}-?[0-9]{5}$", message = "사업자등록번호는 숫자 10자리입니다.")
		String businessRegistrationNumber,
		@NotBlank @Size(max = 100) String companyName,
		@NotBlank @Email @Size(max = 254) String email,
		@NotNull UUID challengeId,
		@NotBlank @Size(max = 128) String emailVerificationProof) {
	}
}
