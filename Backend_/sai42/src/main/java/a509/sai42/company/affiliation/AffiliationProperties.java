package a509.sai42.company.affiliation;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 가입 중 자동 소속 확인 설정(API 명세 6.2).
 *
 * @param lookupBudget      홈페이지 조회 전체 상한. 넘으면 남은 출처를 부르지 않는다
 * @param policyVersion     도메인 비교 정책 버전(126 verification_policy_version)
 * @param freeEmailDomains  무료 메일 등록 도메인
 * @param platformDomains   여러 회사가 함께 쓰는 블로그·홈페이지 빌더 등록 도메인
 */
@ConfigurationProperties(prefix = "sai42.affiliation")
public record AffiliationProperties(Duration lookupBudget, String policyVersion, List<String> freeEmailDomains,
									List<String> platformDomains) {

	public AffiliationProperties {
		lookupBudget = lookupBudget == null ? Duration.ofSeconds(13) : lookupBudget;
		policyVersion = policyVersion == null ? "etld1-v1" : policyVersion;
		freeEmailDomains = freeEmailDomains == null ? List.of() : List.copyOf(freeEmailDomains);
		platformDomains = platformDomains == null ? List.of() : List.copyOf(platformDomains);
	}

	Set<String> freeEmailDomainSet() {
		return lowercase(freeEmailDomains);
	}

	Set<String> platformDomainSet() {
		return lowercase(platformDomains);
	}

	private static Set<String> lowercase(List<String> domains) {
		return domains.stream().map(domain -> domain.strip().toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
	}
}
