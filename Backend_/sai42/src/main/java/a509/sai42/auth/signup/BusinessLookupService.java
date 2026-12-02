package a509.sai42.auth.signup;

import java.util.UUID;

import org.springframework.stereotype.Service;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.auth.AuthRateLimits;
import a509.sai42.auth.EmailAddresses;
import a509.sai42.auth.verification.EmailVerificationService;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.affiliation.AutoAffiliationVerifier;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.BusinessCheck;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.PendingVerification;
import a509.sai42.company.affiliation.CompanyNames;
import a509.sai42.company.onboarding.CompanyOnboardingService;
import a509.sai42.company.onboarding.CompanyOnboardingService.Preview;

/**
 * 가입 전 사업자 확인(API 명세 6.3). 계정을 만들지 않고 가입 화면에 관심 분야 단계 필요 여부와 예상 경로를 알려준다.
 * <ol>
 *   <li>이메일 인증 proof 확인(소비하지 않음, 이메일이 challenge와 같아야 함). 인증하지 않은 사람의 기업 열거를 막는다</li>
 *   <li>기업 확인 호출 제한(가입과 같은 challenge·IP·사업자번호 버킷). DB 기업 정보는 이 뒤에만 본다</li>
 *   <li>잠금 없이 기업·관리자 미리 보기. 최종 판단은 가입(6.2)이 기업 행을 잠근 뒤 다시 한다</li>
 *   <li>기존 기업은 저장된 기업명과 다르면 422 COMPANY_NAME_MISMATCH(외부 조회 전)</li>
 *   <li>국세청 상태 확인. 관리자 없는 기업(새 기업 포함)은 금융위 조회와 홈페이지 비교까지 한다. 조회 실패는 502,
 *       계속사업자가 아니면 상태만 응답(가입이 거절되므로 기업 정보 비노출)</li>
 *   <li>새 기업은 금융위 상호와 다르면 422 COMPANY_NAME_MISMATCH. 나라장터에만 있는 기업의 상호는 가입(6.2)에서 검사한다</li>
 *   <li>관리자 없는 기업은 결과를 {@link SignupLookupCache}에 두고 나라장터를 백그라운드로 조회한다.
 *       다시 부르면 보관 결과를 쓰고, 가입(6.2)도 이 결과(국세청 상태 포함)를 이어 써서 남은 시간만 기다린다</li>
 * </ol>
 * 관리자 후보가 있는지는 알려주지 않는다(관리자 없음과 같게 응답).
 */
@Service
public class BusinessLookupService {

	private final EmailVerificationService emailVerification;
	private final AuthRateLimits rateLimits;
	private final AutoAffiliationVerifier verifier;
	private final CompanyOnboardingService onboarding;
	private final SignupLookupCache lookupCache;

	public BusinessLookupService(EmailVerificationService emailVerification, AuthRateLimits rateLimits,
		AutoAffiliationVerifier verifier, CompanyOnboardingService onboarding, SignupLookupCache lookupCache) {
		this.emailVerification = emailVerification;
		this.rateLimits = rateLimits;
		this.verifier = verifier;
		this.onboarding = onboarding;
		this.lookupCache = lookupCache;
	}

	/**
	 * @param email                  6.1에서 인증한 이메일(challenge와 같아야 함)
	 * @param businessRegistrationNo 숫자 10자리(하이픈 제거)
	 * @param companyName            가입 폼의 기업명
	 * @param clientIp               호출 제한용 클라이언트 IP
	 */
	public BusinessLookup lookup(UUID challengeId, String email, String emailVerificationProof,
		String businessRegistrationNo, String companyName, String clientIp) {
		emailVerification.checkProof(challengeId, email, emailVerificationProof);
		rateLimits.checkCompanyLookup(challengeId, clientIp, businessRegistrationNo);

		// 응답에 기업 정보를 담는 것은 계속사업자 확인 뒤다. 여기서는 조회 범위를 정하는 데만 쓴다
		Preview preview = onboarding.preview(businessRegistrationNo);
		if (preview.existing()) {
			// 저장된 기업명은 외부 조회 없이 비교할 수 있어 국세청보다 먼저 본다(가입 6.2와 같은 순서)
			SignupCompanyNames.requireMatch(companyName, preview.companyName());
		}
		String normalizedEmail = EmailAddresses.normalize(email);
		// 관리자 있는 기업은 가입 때도 홈페이지를 조회하지 않으므로 국세청만 본다. 관리자 없는 기업은 결과를 보관해
		// 나라장터를 백그라운드로 조회하고, 다시 부르면(기업명을 고쳐 재확인 등) 외부 조회 없이 보관 결과를 쓴다
		PendingVerification pending = preview.adminExists() ? verifier.beginBusinessOnly(businessRegistrationNo)
			: lookupCache.findOrBegin(challengeId, businessRegistrationNo, normalizedEmail,
				() -> verifier.begin(businessRegistrationNo, normalizedEmail));
		if (pending.businessCheck() == BusinessCheck.LOOKUP_FAILED) {
			throw new BusinessException(AuthErrorCode.BUSINESS_STATUS_LOOKUP_FAILED);
		}
		BusinessStatus status = BusinessStatus.fromNtsCode(pending.ntsStatusCode());
		if (status != BusinessStatus.ACTIVE) {
			return BusinessLookup.inactive(status);
		}
		if (!preview.existing()) {
			SignupCompanyNames.requireMatch(companyName, pending.officialCompanyName());
		}

		ExpectedPath path = !preview.existing() ? ExpectedPath.NEW_COMPANY
			: preview.adminExists() ? ExpectedPath.JOIN_APPROVAL : ExpectedPath.ADMIN_VERIFICATION;
		return new BusinessLookup(status, preview.existing(),
			preview.existing() ? CompanyNames.mask(preview.companyName()) : null,
			preview.adminExists() ? AdminStatus.CONFIRMED_ADMIN_EXISTS : AdminStatus.NO_CONFIRMED_ADMIN,
			!preview.existing(), path);
	}

	/**
	 * 계속사업자가 아니면 businessStatus만 채우고 나머지는 null이다.
	 */
	public record BusinessLookup(BusinessStatus businessStatus, Boolean existingCompany, String maskedCompanyName,
								 AdminStatus adminStatus, Boolean interestIndustriesRequired,
								 ExpectedPath expectedPath) {

		static BusinessLookup inactive(BusinessStatus status) {
			return new BusinessLookup(status, null, null, null, null, null);
		}
	}

	/**
	 * 국세청 상태. 01 계속사업자, 02 휴업자, 03 폐업자, 그 밖(미등록 포함)은 UNKNOWN.
	 */
	public enum BusinessStatus {
		ACTIVE,
		SUSPENDED,
		CLOSED,
		UNKNOWN;

		static BusinessStatus fromNtsCode(String ntsStatusCode) {
			if (ntsStatusCode == null) {
				return UNKNOWN;
			}
			return switch (ntsStatusCode) {
				case "01" -> ACTIVE;
				case "02" -> SUSPENDED;
				case "03" -> CLOSED;
				default -> UNKNOWN;
			};
		}
	}

	public enum AdminStatus {
		CONFIRMED_ADMIN_EXISTS,
		// 관리자 후보만 있거나 아무도 없음(후보 존재는 알려주지 않음)
		NO_CONFIRMED_ADMIN
	}

	/**
	 * 가입하면 예상되는 경로. 자동 소속 확인 결과는 가입 시 판정하므로 여기서는 알려주지 않는다.
	 */
	public enum ExpectedPath {
		// 새 기업 생성(관심 분야 필수) 후 자동 소속 확인
		NEW_COMPANY,
		// 관리자가 있는 기업: 관리자 가입 승인 대기
		JOIN_APPROVAL,
		// 관리자 없는 기존 기업: 자동 소속 확인, 실패하면 서류 확인
		ADMIN_VERIFICATION
	}
}
