package a509.sai42.company.onboarding;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.Company;
import a509.sai42.company.CompanyInterestField;
import a509.sai42.company.CompanyInterestFieldRepository;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.abandonment.CompanyAbandonmentCleanup;
import a509.sai42.company.affiliation.AutoAffiliationVerifier;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.AutoAffiliationResult;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.AutoResultReason;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequest.AutoVerification;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.api.ConnectionStatus;
import a509.sai42.company.membership.CompanyJoinRequest;
import a509.sai42.company.membership.CompanyJoinRequestRepository;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.membership.MembershipCommandService.JoinPending;
import a509.sai42.company.profile.ProfileChangeOutbox;
import tools.jackson.databind.json.JsonMapper;

/**
 * 가입 중 기업 생성·연결(API 명세 6.2 처리 순서 4, 4.1 가입 시 연결 결과). 외부 조회는 호출자가 트랜잭션 밖에서 끝낸다.
 */
@Service
public class CompanyOnboardingService {

	private final CompanyRepository companies;
	private final CompanyMemberRepository members;
	private final CompanyJoinRequestRepository joinRequests;
	private final CompanyAffiliationRequestRepository affiliationRequests;
	private final CompanyInterestFieldRepository interestFields;
	private final MembershipCommandService membershipCommands;
	private final AutoAffiliationVerifier verifier;
	private final JsonMapper jsonMapper;
	private final ProfileChangeOutbox profileChanges;
	private final CompanyAbandonmentCleanup abandonmentCleanup;
	private final CompanyOnboardingRepository onboardings;
	private final Clock clock;

	public CompanyOnboardingService(CompanyRepository companies, CompanyMemberRepository members,
		CompanyJoinRequestRepository joinRequests, CompanyAffiliationRequestRepository affiliationRequests,
		CompanyInterestFieldRepository interestFields, MembershipCommandService membershipCommands,
		AutoAffiliationVerifier verifier, JsonMapper jsonMapper, ProfileChangeOutbox profileChanges,
		CompanyAbandonmentCleanup abandonmentCleanup, CompanyOnboardingRepository onboardings, Clock clock) {
		this.abandonmentCleanup = abandonmentCleanup;
		this.onboardings = onboardings;
		this.clock = clock;
		this.companies = companies;
		this.members = members;
		this.joinRequests = joinRequests;
		this.affiliationRequests = affiliationRequests;
		this.interestFields = interestFields;
		this.membershipCommands = membershipCommands;
		this.verifier = verifier;
		this.jsonMapper = jsonMapper;
		this.profileChanges = profileChanges;
	}

	/**
	 * 잠금 없이 기업·관리자 존재와 정리가 끝난 기업인지를 미리 본다. 관심 분야 필요 여부와 홈페이지 조회 여부를 정하는 데만
	 * 쓰고, 최종 판단은 join이 기업 행을 잠근 뒤 다시 한다.
	 */
	@Transactional(readOnly = true)
	public Preview preview(String businessRegistrationNo) {
		return companies.findByBusinessRegistrationNo(businessRegistrationNo)
			.map(company -> new Preview(true, members.existsCurrentAdmin(company.getId()),
				company.getCompanyNameCache(), abandonmentCleanup.isFreshStart(company.getId(), clock.instant())))
			.orElse(new Preview(false, false, null, false));
	}

	/**
	 * 기업을 찾거나 만들고, 기업 행을 잠근 뒤 현재 관리자 유무에 따라 연결한다. 정리가 끝난 기업(잠근 뒤 다시 판단)은
	 * 처음 가입하는 기업처럼 다시 시작한다(restartCleaned).
	 * <ul>
	 *   <li>관리자 있음: 가입 승인 대기 + 가입 요청. 홈페이지 조회 결과가 없어도 된다</li>
	 *   <li>관리자 없음 + 자동 확인 통과: 최초 관리자 확정 + 126 APPROVED</li>
	 *   <li>관리자 없음 + 자동 확인 실패: 관리자 후보 + 126 DOCUMENTS_REQUIRED</li>
	 * </ul>
	 * 미리 볼 때는 관리자가 있어 홈페이지를 조회하지 않았는데 잠근 뒤 관리자가 없으면 HomepageCheckRequiredException을
	 * 던진다(호출자는 롤백 후 홈페이지 조회부터 다시 한다).
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public OnboardingResult join(JoinCommand command) {
		AutoAffiliationResult auto = command.auto();
		String nameCache = auto.officialCompanyName() != null ? auto.officialCompanyName() : command.companyName();
		LockedCompany locked = findOrCreateLocked(command.businessRegistrationNo(), nameCache,
			command.interestFieldIds(), command.userId(), command.now());
		UUID companyId = locked.companyId();
		boolean created = locked.created()
			|| restartCleaned(companyId, nameCache, command.interestFieldIds(), command.userId(), command.now());

		if (members.existsCurrentAdmin(companyId)) {
			boolean domainVerified = auto.isAutoVerified() || verifier.sameRegistrableDomain(command.normalizedEmail(),
				affiliationRequests.findConfirmedDomain(companyId).orElse(null));
			JoinPending pending = membershipCommands.requestToJoin(command.userId(), companyId, domainVerified,
				command.now());
			return OnboardingResult.of(companyId, created, pending.member(), null, pending.joinRequest());
		}
		if (!auto.homepageChecked()) {
			throw new HomepageCheckRequiredException();
		}

		AutoVerification verification = toAutoVerification(auto);
		if (auto.isAutoVerified()) {
			CompanyMember admin = membershipCommands.confirmFirstAdmin(command.userId(), companyId, command.now());
			CompanyAffiliationRequest approved = affiliationRequests.save(
				CompanyAffiliationRequest.autoApproved(companyId, command.userId(), verification, command.now()));
			return OnboardingResult.of(companyId, created, admin, approved, null);
		}
		CompanyMember candidate = membershipCommands.registerAdminCandidate(command.userId(), companyId);
		// 확정 당시 후보가 없어 보내지 않은 공개 프로필 분석을 요청한다(API 10.1). 기업 행을 잠근 뒤라 동시 가입에도 한 번만 남는다
		profileChanges.recordForNewCandidate(companyId, command.userId(), command.now());
		CompanyAffiliationRequest documentsRequired = affiliationRequests.save(
			CompanyAffiliationRequest.documentsRequired(companyId, command.userId(), verification));
		return OnboardingResult.of(companyId, created, candidate, documentsRequired, null);
	}

	/**
	 * 사업자번호로 기업을 찾거나 만들고 기업 행을 잠근다. 새로 만들었으면 확인 시각과 관심 분야를 남긴다.
	 */
	private LockedCompany findOrCreateLocked(String businessRegistrationNo, String nameCache, List<UUID> interestFieldIds,
		UUID userId, Instant now) {
		boolean created = companies.insertIfAbsent(IdGenerator.newId(), businessRegistrationNo, nameCache) == 1;
		UUID companyId = companies.findByBusinessRegistrationNo(businessRegistrationNo).map(Company::getId)
			.orElseThrow();
		Company company = companies.findByIdForUpdate(companyId).orElseThrow();
		if (created) {
			if (interestFieldIds.isEmpty()) {
				throw new IllegalStateException("새 기업은 관심 분야를 미리 검사한 뒤 만들어야 합니다.");
			}
			company.markVerified(now);
			saveInterests(companyId, interestFieldIds, userId, now);
		}
		return new LockedCompany(companyId, created);
	}

	/**
	 * 기업 행을 잠근 뒤 정리가 끝난 기업이면 처음 가입하는 기업처럼 다시 시작한다. 보관 기간이 지났는데 아직
	 * 정리 전이면 연결 전에 정리를 먼저 끝내고, 기업명 캐시·확인 시각을 새로 남긴 뒤 관심 분야를 저장한다(정리 뒤라 지워지지
	 * 않는다). 정리가 끝난 기업이 아니면 아무것도 하지 않는다(받은 관심 분야는 기존 기업 규칙대로 무시).
	 *
	 * @return 다시 시작했으면 true(가입 결과는 새 기업과 같다)
	 */
	private boolean restartCleaned(UUID companyId, String nameCache, List<UUID> interestFieldIds, UUID userId,
		Instant now) {
		if (!abandonmentCleanup.isFreshStart(companyId, now)) {
			return false;
		}
		// 미리 볼 때는 기존 기업이었는데 잠근 뒤 정리가 끝난 기업이 됐다(드묾). 관심 분야를 골라 다시 가입한다
		if (interestFieldIds.isEmpty()) {
			throw new BusinessException(AuthErrorCode.INTEREST_INDUSTRIES_REQUIRED);
		}
		abandonmentCleanup.finishIfDue(companyId, now);
		companies.findById(companyId).orElseThrow().restart(nameCache, now);
		saveInterests(companyId, interestFieldIds, userId, now);
		return true;
	}

	private void saveInterests(UUID companyId, List<UUID> interestFieldIds, UUID userId, Instant now) {
		interestFieldIds.forEach(fieldId ->
			interestFields.save(new CompanyInterestField(companyId, fieldId, userId, now)));
	}

	private record LockedCompany(UUID companyId, boolean created) {
	}

	/**
	 * 같은 멱등 키로 다시 요청했을 때 현재 연결 상태로 가입 결과를 다시 만든다.
	 */
	@Transactional(readOnly = true)
	public OnboardingResult currentResult(UUID userId) {
		CompanyMember member = members.findByUserIdAndEndedAtIsNull(userId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		UUID companyId = member.getCompanyId();
		boolean created = onboardings.startedCompany(companyId, member.getId());
		CompanyAffiliationRequest affiliation = affiliationRequests
			.findFirstByCompanyIdAndRequesterUserIdOrderByIdDesc(companyId, userId).orElse(null);
		CompanyJoinRequest joinRequest = joinRequests.findFirstByCompanyIdAndRequesterUserIdOrderByIdDesc(companyId,
			userId).orElse(null);
		return OnboardingResult.of(companyId, created, member, affiliation, joinRequest);
	}

	private AutoVerification toAutoVerification(AutoAffiliationResult auto) {
		return new AutoVerification(auto.ntsStatusCode(), auto.homepageDomain(), auto.homepageSource(),
			auto.domainMatched(), auto.reason().name(), jsonMapper.writeValueAsString(auto.basis()),
			String.valueOf(auto.basis().get("policyVersion")));
	}

	/**
	 * @param companyExists 사업자번호로 기업이 이미 있음
	 * @param adminExists   현재 관리자가 있음(잠금 없이 본 값)
	 * @param companyName   기존 기업의 기업명 캐시. 기업이 없으면 null
	 * @param freshStart    정리가 끝난 기업이라 처음 가입하는 기업처럼 다시 시작한다(잠금 없이 본 값)
	 */
	public record Preview(boolean companyExists, boolean adminExists, String companyName, boolean freshStart) {

		/** 기존 기업으로 가입한다(기업이 있고 정리가 끝난 기업이 아님). 아니면 새 기업과 같은 흐름이다. */
		public boolean existing() {
			return companyExists && !freshStart;
		}
	}

	/**
	 * @param companyName     가입자가 입력한 기업명(공식 상호를 못 찾았을 때 기업명 캐시로 쓴다)
	 * @param interestFieldIds 활성 관심 분야 코드 ID. 새 기업·정리가 끝난 기업일 때만 쓰고 기존 기업이면 무시한다
	 * @param auto            국세청 확인(필수)과 홈페이지 조회 결과(관리자 있는 기업이면 생략 가능)
	 */
	public record JoinCommand(UUID userId, String normalizedEmail, String businessRegistrationNo, String companyName,
							  List<UUID> interestFieldIds, AutoAffiliationResult auto, Instant now) {

		public JoinCommand {
			interestFieldIds = List.copyOf(interestFieldIds);
		}
	}

	/**
	 * @param autoResultReason 자동 확인 결과 사유. 홈페이지를 조회하지 않은 가입(관리자 있는 기업)이면 null
	 */
	public record OnboardingResult(UUID companyId, boolean companyCreated, CompanyRole companyRole,
								   ConnectionStatus connectionStatus, boolean domainVerified,
								   UUID affiliationVerificationId, String autoResultReason, UUID joinRequestId) {

		static OnboardingResult of(UUID companyId, boolean created, CompanyMember member,
			CompanyAffiliationRequest affiliation, CompanyJoinRequest joinRequest) {
			return new OnboardingResult(companyId, created, member.getCompanyRole(), member.getConnectionStatus(),
				member.isDomainVerified(), affiliation == null ? null : affiliation.getId(),
				affiliation == null ? null : affiliation.getAutoResultReason(),
				joinRequest == null ? null : joinRequest.getId());
		}

		public boolean autoVerified() {
			return AutoResultReason.MATCHED.name().equals(autoResultReason);
		}
	}

	/**
	 * 잠근 뒤 관리자가 없어 홈페이지 조회 결과가 필요해졌다.
	 */
	public static class HomepageCheckRequiredException extends RuntimeException {

		HomepageCheckRequiredException() {
			super("관리자가 없는 기업이라 홈페이지 조회 결과가 필요합니다.");
		}
	}
}
