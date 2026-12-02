package a509.sai42.company.affiliation;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.stereotype.Component;

import a509.sai42.company.affiliation.AffiliationEnums.HomepageSource;
import a509.sai42.company.affiliation.DomainMatcher.HomepageCheck;
import a509.sai42.company.affiliation.DomainMatcher.HomepageOutcome;
import a509.sai42.integration.fsc.FscCorpOutlineClient;
import a509.sai42.integration.fsc.FscCorpOutlineClient.FscCorpOutline;
import a509.sai42.integration.nts.NtsBusinessStatusClient;
import a509.sai42.integration.nts.NtsBusinessStatusClient.NtsBusinessStatus;
import a509.sai42.integration.procurement.vendor.G2bVendorClient;
import a509.sai42.integration.support.ExternalLookupException;

/**
 * 가입 중 자동 소속 확인(API 명세 6.2 처리 순서 2·3). DB 트랜잭션 밖에서 호출한다.
 * <ol>
 *   <li>국세청 계속사업자 확인(필수). 계속사업자가 아니거나 조회 실패면 가입 자체를 막는다(호출자가 오류로 바꿈)</li>
 *   <li>무료 메일이면 홈페이지를 조회하지 않고 FREE_EMAIL</li>
 *   <li>홈페이지 출처를 금융위 → 나라장터 순으로 조회하고, 이메일과 등록 도메인이 같으면 바로 멈춘다.
 *       나라장터는 홈페이지 보유율이 더 높지만(SW 낙찰 기업 표본 59%, 금융위 26%) 응답 편차가 커서(실측 0.1~9초)
 *       금융위로 확인되지 않을 때 부르고, 전체 시간 상한을 넘으면 부르지 않는다.
 *       DART는 쓰지 않는다: AI·SW 용역 낙찰 기업 표본 100곳 중 금융위에 없고 DART에만 홈페이지가 있는 경우가
 *       0곳이었다(같은 금감원 원천, 2026-10-28 실측)</li>
 * </ol>
 * 결과 사유 우선순위: 일치(MATCHED) → 조회 오류·시간 초과(API_ERROR, 오류난 출처가 일치였을 수 있음) →
 * 불일치(DOMAIN_MISMATCH) → 홈페이지 없음(HOMEPAGE_NOT_FOUND).
 */
@Component
public class AutoAffiliationVerifier {

	private final NtsBusinessStatusClient ntsClient;
	private final FscCorpOutlineClient fscClient;
	private final G2bVendorClient g2bClient;
	private final DomainMatcher domainMatcher;
	private final AffiliationProperties properties;
	private final Clock clock;

	public AutoAffiliationVerifier(NtsBusinessStatusClient ntsClient, FscCorpOutlineClient fscClient,
		G2bVendorClient g2bClient, DomainMatcher domainMatcher,
		AffiliationProperties properties, Clock clock) {
		this.ntsClient = ntsClient;
		this.fscClient = fscClient;
		this.g2bClient = g2bClient;
		this.domainMatcher = domainMatcher;
		this.properties = properties;
		this.clock = clock;
	}

	/**
	 * @param businessRegistrationNo 숫자 10자리
	 * @param normalizedEmail        정규화한 가입 이메일
	 */
	public AutoAffiliationResult verify(String businessRegistrationNo, String normalizedEmail) {
		return complete(begin(businessRegistrationNo, normalizedEmail));
	}

	/**
	 * 앞 단계: 국세청 확인과 금융위 조회까지 한다. 국세청 실패·비활성이면 여기서 결과가 정해지고, 아니면 나라장터 단계
	 * ({@link #continueLookup})가 남는다(금융위로 일치했으면 나라장터를 부르지 않음).
	 * 무료 메일은 홈페이지를 비교하지 않지만(FREE_EMAIL) 가입 기업명 검사를 위해 상호는 조회한다.
	 *
	 * @param businessRegistrationNo 숫자 10자리
	 * @param normalizedEmail        정규화한 가입 이메일
	 */
	public PendingVerification begin(String businessRegistrationNo, String normalizedEmail) {
		Instant checkedAt = clock.instant();
		NtsBusinessStatus businessStatus;
		try {
			businessStatus = ntsClient.lookup(businessRegistrationNo);
		} catch (ExternalLookupException e) {
			return PendingVerification.decided(AutoAffiliationResult.businessCheckFailed(BusinessCheck.LOOKUP_FAILED,
				null));
		}
		if (!businessStatus.isActive()) {
			return PendingVerification.decided(AutoAffiliationResult.businessCheckFailed(BusinessCheck.NOT_ACTIVE,
				businessStatus.statusCode()));
		}

		String emailDomain = normalizedEmail.substring(normalizedEmail.indexOf('@') + 1);
		String emailRegistrable = domainMatcher.registrableDomain(emailDomain).orElse(emailDomain);
		Map<String, Object> basis = new LinkedHashMap<>();
		basis.put("policyVersion", properties.policyVersion());
		basis.put("checkedAt", checkedAt.toString());
		basis.put("ntsStatusCode", businessStatus.statusCode());
		basis.put("emailDomain", emailRegistrable);

		Lookup lookup = new Lookup(businessRegistrationNo, emailRegistrable,
			checkedAt.plus(properties.lookupBudget()), businessStatus.statusCode(), basis,
			!domainMatcher.isFreeEmail(emailDomain));
		lookup.runFsc();
		return new PendingVerification(null, lookup);
	}

	/**
	 * 뒤 단계: 앞 단계로 끝나지 않았으면 나라장터를 조회한다. 여러 번 불러도 한 번만 조회한다.
	 */
	public void continueLookup(PendingVerification pending) {
		if (pending.lookup != null) {
			pending.lookup.runG2b();
		}
	}

	/**
	 * 남은 나라장터 단계를 마치고 최종 결과를 만든다.
	 */
	public AutoAffiliationResult complete(PendingVerification pending) {
		if (pending.decided != null) {
			return pending.decided;
		}
		Lookup lookup = pending.lookup;
		lookup.runG2b();
		Map<String, Object> basis = new LinkedHashMap<>(lookup.basis);
		if (!lookup.compareDomain) {
			// 홈페이지를 비교하지 않았으므로 출처별 결과는 비운다(상호 조회는 가입 기업명 검사용)
			basis.put("sources", List.of());
			return AutoAffiliationResult.homepage(lookup.ntsStatusCode, AutoResultReason.FREE_EMAIL, null, null, null,
				lookup.officialName, basis);
		}
		basis.put("sources", List.copyOf(lookup.attempts));
		return AutoAffiliationResult.homepage(lookup.ntsStatusCode, lookup.reason(), lookup.resultSource(),
			lookup.resultDomain(), lookup.domainMatched(), lookup.officialName, basis);
	}

	/**
	 * 국세청 계속사업자 확인만 한다. 관리자가 이미 있는 기업의 가입자는 결과와 관계없이 관리자 승인이 필요하므로
	 * 홈페이지를 조회하지 않는다(reason null).
	 */
	public AutoAffiliationResult verifyBusinessOnly(String businessRegistrationNo) {
		NtsBusinessStatus businessStatus;
		try {
			businessStatus = ntsClient.lookup(businessRegistrationNo);
		} catch (ExternalLookupException e) {
			return AutoAffiliationResult.businessCheckFailed(BusinessCheck.LOOKUP_FAILED, null);
		}
		if (!businessStatus.isActive()) {
			return AutoAffiliationResult.businessCheckFailed(BusinessCheck.NOT_ACTIVE, businessStatus.statusCode());
		}
		return new AutoAffiliationResult(BusinessCheck.ACTIVE, businessStatus.statusCode(), null, null, null, null,
			null, Map.of());
	}

	/**
	 * {@link #verifyBusinessOnly}를 앞 단계 형태로 돌려준다(뒤 단계 없음). 홈페이지 조회 여부와 관계없이
	 * 국세청 결과를 같은 방식으로 읽으려는 호출자용.
	 */
	public PendingVerification beginBusinessOnly(String businessRegistrationNo) {
		return PendingVerification.decided(verifyBusinessOnly(businessRegistrationNo));
	}

	/**
	 * 이메일 등록 도메인이 기업의 확인된 홈페이지 등록 도메인과 같은지(외부 호출 없음). 가입 승인 화면 참고용.
	 */
	public boolean sameRegistrableDomain(String normalizedEmail, String verifiedHomepageDomain) {
		if (verifiedHomepageDomain == null) {
			return false;
		}
		String emailDomain = normalizedEmail.substring(normalizedEmail.indexOf('@') + 1);
		return domainMatcher.registrableDomain(emailDomain).map(verifiedHomepageDomain::equals).orElse(false);
	}

	/**
	 * 앞 단계까지 마친 자동 확인. 결과가 이미 정해졌으면 decided, 아니면 나라장터 단계가 남은 lookup을 가진다.
	 * 나라장터 단계는 다른 스레드에서 돌 수 있어 Lookup이 동기화한다.
	 */
	public static final class PendingVerification {

		private final AutoAffiliationResult decided;
		private final Lookup lookup;

		private PendingVerification(AutoAffiliationResult decided, Lookup lookup) {
			this.decided = decided;
			this.lookup = lookup;
		}

		static PendingVerification decided(AutoAffiliationResult result) {
			return new PendingVerification(result, null);
		}

		/**
		 * 국세청 결과. ACTIVE가 아니면 홈페이지 조회를 하지 않았다.
		 */
		public BusinessCheck businessCheck() {
			return decided != null ? decided.businessCheck() : BusinessCheck.ACTIVE;
		}

		public String ntsStatusCode() {
			return decided != null ? decided.ntsStatusCode() : lookup.ntsStatusCode;
		}

		/**
		 * 지금까지 확보한 공식 상호. 금융위 상호가 있으면 그것이고, 없으면 나라장터 단계가 끝났을 때만 나라장터 상호다
		 * (아직이면 null). 나라장터 단계를 기다리지 않는다.
		 */
		public String officialCompanyName() {
			return lookup != null ? lookup.officialName() : null;
		}
	}

	/**
	 * 출처 하나씩 조회하며 결과를 모은다. 금융위(앞 단계)와 나라장터(뒤 단계)를 따로 부를 수 있다.
	 */
	private final class Lookup {

		private final String businessRegistrationNo;
		private final String emailRegistrable;
		private final Instant deadline;
		private final String ntsStatusCode;
		// 정책·시각·국세청 상태·이메일 도메인. 출처별 결과(sources)는 complete에서 붙인다
		private final Map<String, Object> basis;
		// false(무료 메일)면 홈페이지를 비교하지 않고 상호만 모은다
		private final boolean compareDomain;
		private final List<Map<String, Object>> attempts = new ArrayList<>();

		private HomepageSource matchedSource;
		private String matchedDomain;
		private HomepageSource firstMismatchSource;
		private String firstMismatchDomain;
		private boolean incomplete;
		// 사업자 확인(6.3)이 기업명 검사로 읽는다. 백그라운드 나라장터 조회가 잠금을 잡고 있어도 기다리지 않게 volatile
		private volatile String officialName;
		private boolean g2bDone;

		Lookup(String businessRegistrationNo, String emailRegistrable, Instant deadline, String ntsStatusCode,
			Map<String, Object> basis, boolean compareDomain) {
			this.businessRegistrationNo = businessRegistrationNo;
			this.emailRegistrable = emailRegistrable;
			this.deadline = deadline;
			this.ntsStatusCode = ntsStatusCode;
			this.basis = basis;
			this.compareDomain = compareDomain;
		}

		// 나라장터 단계가 다른 스레드에서 돌 수 있어 결과 필드를 같은 잠금 아래에서 쓴다
		synchronized void runFsc() {
			tryFsc();
		}

		String officialName() {
			return officialName;
		}

		/**
		 * 금융위로 일치했거나, 상호만 모으는데 금융위 상호가 있으면 부르지 않는다. 한 번만 조회한다.
		 */
		synchronized void runG2b() {
			if (g2bDone) {
				return;
			}
			g2bDone = true;
			if (matchedSource == null && (compareDomain || officialName == null)) {
				tryG2b();
			}
		}

		private void tryFsc() {
			if (budgetExhausted(HomepageSource.FSC)) {
				return;
			}
			try {
				Optional<FscCorpOutline> outline = fscClient.lookup(businessRegistrationNo);
				outline.ifPresent(found -> officialName = found.corpName());
				if (compareDomain) {
					evaluate(HomepageSource.FSC, outline.map(FscCorpOutline::homepageUrl).orElse(null));
				}
			} catch (ExternalLookupException e) {
				recordError(HomepageSource.FSC);
			}
		}

		private void tryG2b() {
			if (budgetExhausted(HomepageSource.G2B)) {
				return;
			}
			try {
				Optional<G2bVendorClient.G2bVendor> vendor = g2bClient.lookup(businessRegistrationNo);
				if (officialName == null) {
					officialName = vendor.map(G2bVendorClient.G2bVendor::corpName).orElse(null);
				}
				if (compareDomain) {
					evaluate(HomepageSource.G2B, vendor.map(G2bVendorClient.G2bVendor::homepageUrl).orElse(null));
				}
			} catch (ExternalLookupException e) {
				recordError(HomepageSource.G2B);
			}
		}

		private void evaluate(HomepageSource source, String homepageUrl) {
			HomepageCheck check = domainMatcher.check(homepageUrl, emailRegistrable);
			record(source, check.outcome().name(), check.domain());
			if (check.outcome() == HomepageOutcome.MATCHED) {
				matchedSource = source;
				matchedDomain = check.domain();
			} else if (check.outcome() == HomepageOutcome.MISMATCHED && firstMismatchSource == null) {
				firstMismatchSource = source;
				firstMismatchDomain = check.domain();
			}
		}

		private boolean budgetExhausted(HomepageSource source) {
			if (clock.instant().isBefore(deadline)) {
				return false;
			}
			incomplete = true;
			record(source, "SKIPPED_TIME_BUDGET", null);
			return true;
		}

		private void recordError(HomepageSource source) {
			incomplete = true;
			record(source, "API_ERROR", null);
		}

		private void record(HomepageSource source, String outcome, String domain) {
			Map<String, Object> attempt = new LinkedHashMap<>();
			attempt.put("source", source.name());
			attempt.put("outcome", outcome);
			if (domain != null) {
				attempt.put("domain", domain);
			}
			attempts.add(attempt);
		}

		AutoResultReason reason() {
			if (matchedSource != null) {
				return AutoResultReason.MATCHED;
			}
			if (incomplete) {
				return AutoResultReason.API_ERROR;
			}
			return firstMismatchSource != null ? AutoResultReason.DOMAIN_MISMATCH : AutoResultReason.HOMEPAGE_NOT_FOUND;
		}

		HomepageSource resultSource() {
			return matchedSource != null ? matchedSource : firstMismatchSource;
		}

		String resultDomain() {
			return matchedSource != null ? matchedDomain : firstMismatchDomain;
		}

		Boolean domainMatched() {
			if (matchedSource != null) {
				return true;
			}
			return firstMismatchSource != null && !incomplete ? false : null;
		}
	}

	public enum BusinessCheck {
		ACTIVE,
		// 휴업·폐업·국세청 미등록
		NOT_ACTIVE,
		LOOKUP_FAILED
	}

	public enum AutoResultReason {
		MATCHED,
		FREE_EMAIL,
		HOMEPAGE_NOT_FOUND,
		API_ERROR,
		DOMAIN_MISMATCH
	}

	/**
	 * @param ntsStatusCode       국세청 상태 코드(126 nts_business_status)
	 * @param reason              자동 확인 결과(126 auto_result_reason). 계속사업자가 아니면 null
	 * @param homepageSource      일치한 출처, 불일치면 처음 찾은 출처(126 homepage_source)
	 * @param homepageDomain      비교한 홈페이지 등록 도메인(126 homepage_domain)
	 * @param domainMatched       일치 여부. 비교를 끝내지 못했으면 null(126 domain_matched)
	 * @param officialCompanyName 금융위 상호, 없으면 나라장터 상호(가입 기업명 검사에 쓴다)
	 * @param basis               출처별 조회 결과·정책·시각(126 verification_basis_json)
	 */
	public record AutoAffiliationResult(BusinessCheck businessCheck, String ntsStatusCode, AutoResultReason reason,
										HomepageSource homepageSource, String homepageDomain, Boolean domainMatched,
										String officialCompanyName, Map<String, Object> basis) {

		static AutoAffiliationResult businessCheckFailed(BusinessCheck check, String ntsStatusCode) {
			return new AutoAffiliationResult(check, ntsStatusCode, null, null, null, null, null, Map.of());
		}

		static AutoAffiliationResult homepage(String ntsStatusCode, AutoResultReason reason, HomepageSource source,
			String domain, Boolean matched, String officialName, Map<String, Object> basis) {
			return new AutoAffiliationResult(BusinessCheck.ACTIVE, ntsStatusCode, reason, source, domain, matched,
				officialName, Map.copyOf(basis));
		}

		public boolean isAutoVerified() {
			return reason == AutoResultReason.MATCHED;
		}

		public boolean isBusinessActive() {
			return businessCheck == BusinessCheck.ACTIVE;
		}

		/**
		 * 홈페이지 조회까지 했는지. verifyBusinessOnly 결과면 false.
		 */
		public boolean homepageChecked() {
			return reason != null;
		}
	}
}
