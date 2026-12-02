package a509.sai42.auth.signup;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.auth.AuthRateLimits;
import a509.sai42.auth.EmailAddresses;
import a509.sai42.auth.session.SessionTokenService;
import a509.sai42.auth.session.SessionTokenService.SessionTokens;
import a509.sai42.auth.verification.EmailVerificationService;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.idempotency.ClaimResult.Claim;
import a509.sai42.common.idempotency.IdempotencyService;
import a509.sai42.company.affiliation.AutoAffiliationVerifier;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.AutoAffiliationResult;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.BusinessCheck;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.PendingVerification;
import a509.sai42.company.interest.InterestFieldCatalog;
import a509.sai42.company.onboarding.CompanyOnboardingService;
import a509.sai42.company.onboarding.CompanyOnboardingService.HomepageCheckRequiredException;
import a509.sai42.company.onboarding.CompanyOnboardingService.JoinCommand;
import a509.sai42.company.onboarding.CompanyOnboardingService.OnboardingResult;
import a509.sai42.company.onboarding.CompanyOnboardingService.Preview;
import a509.sai42.company.profile.sync.ProfileSyncService;
import a509.sai42.company.profile.sync.ProfileSyncService.ProfileSyncSummary;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import a509.sai42.user.policy.PolicyConsentService;

/**
 * 회원가입(API 명세 6.2). IdempotencyExecutor 안에서 트랜잭션 밖으로 호출한다.
 * <ol>
 *   <li>트랜잭션 밖(빠르게 실패하는 순서): 비밀번호 정책 → 약관 동의(PolicyConsentService) → 이메일 인증 증명 → 가입된 이메일 → 새 기업이면 관심 분야 →
 *       호출 제한 → 기존 기업이면 저장된 기업명 검사 → 국세청(필수) → 관리자 없는 기업만 홈페이지 조회(사업자 확인
 *       6.3에서 시작한 결과가 있으면 이어 씀) → 새 기업이면 공식 상호(금융위, 없으면 나라장터) 검사 → 비밀번호 해시</li>
 *   <li>트랜잭션 안: 증명 소비 → 계정 생성 → 약관 동의 재검사·기록(기록 시각 기준) → 기업 생성·잠금·연결(CompanyOnboardingService) → 새 기업이면 프로필 최초 수집 등록
 *       (ProfileSyncService) → 멱등 완료 기록</li>
 * </ol>
 * 관리자가 있는 기업의 가입자는 자동 확인 결과와 관계없이 관리자 승인이 필요하므로 홈페이지를 조회하지 않는다.
 */
@Service
public class SignupService {

	static final String RESOURCE_TYPE = "USER";
	private static final Logger log = LoggerFactory.getLogger(SignupService.class);

	private final EmailVerificationService emailVerification;
	private final UserRepository users;
	private final CompanyOnboardingService onboarding;
	private final AutoAffiliationVerifier verifier;
	private final PasswordEncoder passwordEncoder;
	private final IdempotencyService idempotency;
	private final TransactionTemplate transactionTemplate;
	private final SessionTokenService sessionTokens;
	private final AuthRateLimits rateLimits;
	private final ProfileSyncService profileSyncs;
	private final InterestFieldCatalog interestFieldCatalog;
	private final SignupLookupCache lookupCache;
	private final PolicyConsentService policyConsents;
	private final Clock clock;

	public SignupService(EmailVerificationService emailVerification, UserRepository users,
		CompanyOnboardingService onboarding, AutoAffiliationVerifier verifier, PasswordEncoder passwordEncoder,
		IdempotencyService idempotency, TransactionTemplate transactionTemplate, SessionTokenService sessionTokens,
		AuthRateLimits rateLimits, ProfileSyncService profileSyncs, InterestFieldCatalog interestFieldCatalog,
		SignupLookupCache lookupCache, PolicyConsentService policyConsents, Clock clock) {
		this.policyConsents = policyConsents;
		this.emailVerification = emailVerification;
		this.interestFieldCatalog = interestFieldCatalog;
		this.lookupCache = lookupCache;
		this.users = users;
		this.onboarding = onboarding;
		this.verifier = verifier;
		this.passwordEncoder = passwordEncoder;
		this.idempotency = idempotency;
		this.transactionTemplate = transactionTemplate;
		this.sessionTokens = sessionTokens;
		this.rateLimits = rateLimits;
		this.profileSyncs = profileSyncs;
		this.clock = clock;
	}

	public SignupOutcome signUp(Claim claim, SignupCommand command) {
		PasswordPolicy.validate(command.password());
		List<UUID> consents = command.agreedPolicyDocumentVersionIds();
		policyConsents.requireSignupConsents(consents);
		String email = EmailAddresses.normalize(command.email());
		emailVerification.checkProof(command.challengeId(), email, command.emailVerificationProof());
		if (users.existsNotWithdrawnByEmail(email)) {
			throw new BusinessException(AuthErrorCode.EMAIL_ALREADY_EXISTS);
		}

		String brn = command.businessRegistrationNo();
		Preview preview = onboarding.preview(brn);
		// 정리가 끝난 기업은 처음 가입하는 기업과 같다: 관심 분야 필수, 기업명은 옛 이름 대신 공식 상호와 비교
		List<UUID> interestFieldIds = preview.existing() ? List.of()
			: requireInterestFields(command.interestIndustries());
		// 외부 조회(국세청·금융위·나라장터) 전에 센다(challenge 1분 10회, IP 1분 60회, 사업자번호 1분 20회)
		rateLimits.checkCompanyLookup(command.challengeId(), command.clientIp(), brn);
		if (preview.existing()) {
			SignupCompanyNames.requireMatch(command.companyName(), preview.companyName());
		}
		AutoAffiliationResult auto = preview.adminExists() ? verifier.verifyBusinessOnly(brn)
			: verifyHomepage(command.challengeId(), brn, email, preview.existing() ? null : command.companyName());
		requireActiveBusiness(auto);
		String passwordHash = passwordEncoder.encode(command.password());

		SignupOutcome outcome;
		try {
			outcome = complete(claim, command, email, passwordHash, interestFieldIds, consents, auto);
		} catch (HomepageCheckRequiredException e) {
			// 미리 볼 때 있던 관리자가 잠근 뒤 없어졌다(드묾). 홈페이지 조회 결과로 한 번 더 처리한다.
			AutoAffiliationResult full = verifier.verify(brn, email);
			requireActiveBusiness(full);
			outcome = complete(claim, command, email, passwordHash, interestFieldIds, consents, full);
		}
		lookupCache.remove(command.challengeId(), brn);
		return outcome;
	}

	/**
	 * 같은 멱등 키 재요청. 계정을 다시 만들지 않고 현재 연결 상태로 결과를 만든다.
	 */
	public SignupOutcome replay(UUID userId) {
		OnboardingResult result = onboarding.currentResult(userId);
		ProfileSyncSummary profileSync = result.companyCreated()
			? profileSyncs.findInitialBuild(result.companyId()).orElse(null) : null;
		return new SignupOutcome(userId, result, profileSync);
	}

	/**
	 * 가입 커밋 후 자동 로그인(API 명세 6.2). 계정이 활성이 아니거나 세션 저장(Redis)에 실패하면 빈 값이며,
	 * 가입 결과는 그대로 성공이다(호출자가 AUTO_LOGIN_FAILED 경고를 붙임).
	 */
	public Optional<SessionTokens> autoLogin(UUID userId) {
		if (users.findById(userId).filter(User::isActive).isEmpty()) {
			return Optional.empty();
		}
		try {
			return Optional.of(sessionTokens.issue(userId));
		} catch (BusinessException e) {
			log.warn("가입 후 자동 로그인 세션을 만들지 못했습니다. userId={} code={}", userId, e.getErrorCode().code());
			return Optional.empty();
		}
	}

	private SignupOutcome complete(Claim claim, SignupCommand command, String email, String passwordHash,
		List<UUID> interestFieldIds, List<UUID> consents, AutoAffiliationResult auto) {
		try {
			return transactionTemplate.execute(status -> {
				var verifiedAt = emailVerification.consumeForSignup(command.challengeId(), email,
					command.emailVerificationProof());
				if (users.existsNotWithdrawnByEmail(email)) {
					throw new BusinessException(AuthErrorCode.EMAIL_ALREADY_EXISTS);
				}
				User user = users.saveAndFlush(User.signUp(email, command.name(), passwordHash, verifiedAt));
				policyConsents.recordSignupConsents(user.getId(), consents);
				OnboardingResult result = onboarding.join(new JoinCommand(user.getId(), email,
					command.businessRegistrationNo(), command.companyName(), interestFieldIds, auto, clock.instant()));
				// 기업 행은 join에서 잠갔다. 켜진 출처가 없으면 null(가입은 그대로 진행)
				ProfileSyncSummary profileSync = result.companyCreated()
					? profileSyncs.startOrFindInitialBuild(result.companyId()).orElse(null) : null;
				idempotency.complete(claim, RESOURCE_TYPE, user.getId(), 201);
				return new SignupOutcome(user.getId(), result, profileSync);
			});
		} catch (DataIntegrityViolationException e) {
			// 같은 이메일 동시 가입이 uqx_users_active_email에 걸린 경우
			if (users.existsNotWithdrawnByEmail(email)) {
				throw new BusinessException(AuthErrorCode.EMAIL_ALREADY_EXISTS);
			}
			throw e;
		}
	}

	/**
	 * 국세청·홈페이지 조회. 사업자 확인(6.3)에서 시작한 결과가 있으면 이어 쓰고(남은 나라장터 조회만 기다림),
	 * 없으면 처음부터 조회한다. 새 기업이면 공식 상호를 검사한다: 금융위 상호가 다르면 나라장터를 부르기 전에 막고,
	 * 금융위 상호가 없으면 나라장터 상호로 검사한다.
	 *
	 * @param newCompanyName 새 기업·정리가 끝난 기업이면 입력 기업명, 기존 기업이면 null(저장된 기업명으로 이미 검사함)
	 */
	private AutoAffiliationResult verifyHomepage(UUID challengeId, String brn, String email, String newCompanyName) {
		PendingVerification pending = lookupCache.find(challengeId, brn, email)
			.orElseGet(() -> verifier.begin(brn, email));
		if (newCompanyName != null) {
			SignupCompanyNames.requireMatch(newCompanyName, pending.officialCompanyName());
		}
		AutoAffiliationResult auto = verifier.complete(pending);
		if (newCompanyName != null) {
			SignupCompanyNames.requireMatch(newCompanyName, auto.officialCompanyName());
		}
		return auto;
	}

	private List<UUID> requireInterestFields(List<String> codes) {
		if (codes == null || codes.isEmpty()) {
			throw new BusinessException(AuthErrorCode.INTEREST_INDUSTRIES_REQUIRED);
		}
		return interestFieldCatalog.requireSelectable(codes);
	}

	private static void requireActiveBusiness(AutoAffiliationResult auto) {
		if (auto.businessCheck() == BusinessCheck.LOOKUP_FAILED) {
			throw new BusinessException(AuthErrorCode.BUSINESS_STATUS_LOOKUP_FAILED);
		}
		if (!auto.isBusinessActive()) {
			throw new BusinessException(AuthErrorCode.BUSINESS_NOT_ACTIVE);
		}
	}

	/**
	 * @param businessRegistrationNo 숫자 10자리(하이픈 제거)
	 * @param interestIndustries     관심 분야 코드. 새 기업일 때만 필수
	 * @param agreedPolicyDocumentVersionIds 동의한 약관 버전(중복 제거, 받은 순서). 없으면 빈 목록
	 * @param clientIp               호출 제한용 클라이언트 IP(신뢰 프록시 기준). 멱등 해시에는 넣지 않는다
	 */
	public record SignupCommand(String email, String password, String name, UUID challengeId,
								String emailVerificationProof, String businessRegistrationNo, String companyName,
								List<String> interestIndustries, List<UUID> agreedPolicyDocumentVersionIds,
								String clientIp) {
	}

	/**
	 * @param profileSync 새 기업 가입이면 프로필 최초 수집 요청. 기존 기업 가입이거나 켜진 출처가 없으면 null
	 */
	public record SignupOutcome(UUID userId, OnboardingResult onboarding, ProfileSyncSummary profileSync) {
	}
}
