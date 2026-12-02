package a509.sai42.company.affiliation;

import java.net.IDN;
import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import com.google.common.net.InternetDomainName;

/**
 * 이메일 도메인과 홈페이지 주소를 등록 도메인(eTLD+1) 단위로 비교한다(API 명세 6.2).
 * 등록 도메인은 Public Suffix List(Guava 내장)로 구하므로 co.kr처럼 국가 도메인이 끼어도 정확하다.
 * 예: mail.sai42.co.kr → sai42.co.kr, www.sai42.co.kr/about → sai42.co.kr
 */
@Component
@EnableConfigurationProperties(AffiliationProperties.class)
public class DomainMatcher {

	private final Set<String> freeEmailDomains;
	private final Set<String> platformDomains;

	public DomainMatcher(AffiliationProperties properties) {
		this.freeEmailDomains = properties.freeEmailDomainSet();
		this.platformDomains = properties.platformDomainSet();
	}

	/**
	 * 호스트나 URL(스킴·경로·포트 포함 가능)의 등록 도메인. IP 주소·잘못된 주소·공개 접미사 자체는 빈 값.
	 */
	public Optional<String> registrableDomain(String hostOrUrl) {
		if (hostOrUrl == null || hostOrUrl.isBlank()) {
			return Optional.empty();
		}
		try {
			String value = hostOrUrl.strip().toLowerCase(Locale.ROOT);
			String host = URI.create(value.contains("://") ? value : "http://" + value).getHost();
			if (host == null) {
				return Optional.empty();
			}
			String ascii = IDN.toASCII(host.endsWith(".") ? host.substring(0, host.length() - 1) : host);
			if (!InternetDomainName.isValid(ascii)) {
				return Optional.empty();
			}
			InternetDomainName domain = InternetDomainName.from(ascii);
			if (!domain.isUnderPublicSuffix()) {
				return Optional.empty();
			}
			return Optional.of(domain.topPrivateDomain().toString());
		} catch (IllegalArgumentException | IllegalStateException e) {
			return Optional.empty();
		}
	}

	/**
	 * 회사 도메인으로 볼 수 있는 이메일 등록 도메인. 무료 메일·여러 회사가 함께 쓰는 플랫폼 도메인이면 빈 값.
	 * 운영자가 소속을 확인한 관리자의 메일 도메인을 그 기업의 확인 도메인으로 남길 때 쓴다(API 6.17).
	 */
	public Optional<String> companyEmailDomain(String normalizedEmail) {
		String emailDomain = normalizedEmail.substring(normalizedEmail.indexOf('@') + 1);
		if (isFreeEmail(emailDomain)) {
			return Optional.empty();
		}
		return registrableDomain(emailDomain).filter(domain -> !platformDomains.contains(domain));
	}

	public boolean isFreeEmail(String emailDomain) {
		String lower = emailDomain == null ? "" : emailDomain.strip().toLowerCase(Locale.ROOT);
		return freeEmailDomains.contains(lower)
			|| registrableDomain(lower).map(freeEmailDomains::contains).orElse(false);
	}

	/**
	 * 홈페이지 주소를 이메일 등록 도메인과 비교한다.
	 */
	public HomepageCheck check(String homepageUrl, String emailRegistrableDomain) {
		if (homepageUrl == null || homepageUrl.isBlank()) {
			return new HomepageCheck(HomepageOutcome.NOT_FOUND, null);
		}
		Optional<String> domain = registrableDomain(homepageUrl);
		if (domain.isEmpty()) {
			return new HomepageCheck(HomepageOutcome.INVALID, null);
		}
		if (platformDomains.contains(domain.get())) {
			return new HomepageCheck(HomepageOutcome.PLATFORM, domain.get());
		}
		boolean matched = domain.get().equals(emailRegistrableDomain);
		return new HomepageCheck(matched ? HomepageOutcome.MATCHED : HomepageOutcome.MISMATCHED, domain.get());
	}

	public record HomepageCheck(HomepageOutcome outcome, String domain) {
	}

	public enum HomepageOutcome {
		// 출처에 홈페이지 없음
		NOT_FOUND,
		// 주소를 해석할 수 없음(IP·형식 오류) — 없음과 같게 본다
		INVALID,
		// 블로그·홈페이지 빌더 등 공용 도메인 — 일치로 보지 않는다
		PLATFORM,
		MATCHED,
		MISMATCHED
	}
}
