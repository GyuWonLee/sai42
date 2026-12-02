package a509.sai42.user.policy;

import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.user.policy.PolicyDocumentRepository.ConsentEvent;
import a509.sai42.user.policy.PolicyDocumentRepository.PolicyDocument;
import a509.sai42.user.policy.PolicyDocumentRepository.PolicyDocumentContent;

/**
 * 약관 조회(API 명세 6.23, 로그인 없이: SecurityConfig 공개 GET)와 내 동의 이력(로그인).
 */
@RestController
class PolicyDocumentController {

	static final String PATH = "/api/v1/policy-documents";
	static final String MY_CONSENTS_PATH = "/api/v1/users/me/consents";

	private final PolicyConsentService policies;

	PolicyDocumentController(PolicyConsentService policies) {
		this.policies = policies;
	}

	/**
	 * 종류마다 지금 적용 중인 버전. 가입 화면은 이 ID를 동의(6.2 agreedPolicyDocumentVersionIds)로 보낸다.
	 */
	@GetMapping(PATH)
	ApiResponse<List<PolicyDocument>> current() {
		return ApiResponse.ok(policies.current());
	}

	/**
	 * 버전 하나의 본문(마크다운). 은퇴한 버전도 준다(동의한 버전 확인용).
	 */
	@GetMapping(PATH + "/{policyDocumentVersionId}")
	ApiResponse<PolicyDocumentContent> get(@PathVariable UUID policyDocumentVersionId) {
		return ApiResponse.ok(policies.get(policyDocumentVersionId));
	}

	/**
	 * 내 동의 이력, 최근순.
	 */
	@GetMapping(MY_CONSENTS_PATH)
	ApiResponse<List<ConsentEvent>> myConsents(@CurrentUser UUID userId) {
		return ApiResponse.ok(policies.myConsents(userId));
	}
}
