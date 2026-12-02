package a509.sai42.company.affiliation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import a509.sai42.company.affiliation.AffiliationEnums.HomepageSource;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.AutoAffiliationResult;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.AutoResultReason;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.BusinessCheck;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.PendingVerification;
import a509.sai42.integration.fsc.FscCorpOutlineClient;
import a509.sai42.integration.fsc.FscCorpOutlineClient.FscCorpOutline;
import a509.sai42.integration.nts.NtsBusinessStatusClient;
import a509.sai42.integration.nts.NtsBusinessStatusClient.NtsBusinessStatus;
import a509.sai42.integration.procurement.vendor.G2bVendorClient;
import a509.sai42.integration.procurement.vendor.G2bVendorClient.G2bVendor;
import a509.sai42.integration.support.ExternalLookupException;

/**
 * 자동 소속 확인 판정(API 명세 6.2): 국세청 필수, 출처 순서, 일치 시 중단, 결과 사유, 전체 시간 상한.
 */
class AutoAffiliationVerifierTest {

	private static final String BRN = "1234567890";
	private static final NtsBusinessStatus ACTIVE = new NtsBusinessStatus("01", "계속사업자", "일반과세자");

	private final NtsBusinessStatusClient nts = mock(NtsBusinessStatusClient.class);
	private final FscCorpOutlineClient fsc = mock(FscCorpOutlineClient.class);
	private final G2bVendorClient g2b = mock(G2bVendorClient.class);

	@BeforeEach
	void activeBusiness() {
		when(nts.lookup(BRN)).thenReturn(ACTIVE);
	}

	@Test
	void 계속사업자가_아니거나_국세청_조회가_실패하면_홈페이지를_조회하지_않는다() {
		when(nts.lookup(BRN)).thenReturn(new NtsBusinessStatus("03", "폐업자", null));
		assertThat(verifier().verify(BRN, "sample-f280d3f7@example.invalid").businessCheck()).isEqualTo(BusinessCheck.NOT_ACTIVE);

		when(nts.lookup(BRN)).thenThrow(new ExternalLookupException("NTS", "TRANSPORT_ERROR"));
		assertThat(verifier().verify(BRN, "sample-f280d3f7@example.invalid").businessCheck())
			.isEqualTo(BusinessCheck.LOOKUP_FAILED);
		verify(fsc, never()).lookup(anyString());
	}

	@Test
	void 무료_메일은_홈페이지를_비교하지_않고_FREE_EMAIL이지만_상호는_조회한다() {
		when(fsc.lookup(BRN)).thenReturn(Optional.of(new FscCorpOutline("(주)사이42", "www.naver.com", null)));

		AutoAffiliationResult result = verifier().verify(BRN, "sample-282a6191@example.invalid");

		assertThat(result.reason()).isEqualTo(AutoResultReason.FREE_EMAIL);
		assertThat(result.isAutoVerified()).isFalse();
		assertThat(result.homepageSource()).isNull();
		assertThat(result.officialCompanyName()).isEqualTo("(주)사이42");
		assertThat(sourceOutcomes(result)).isEmpty();
		// 금융위 상호가 있으면 나라장터는 부르지 않는다
		verify(g2b, never()).lookup(anyString());
	}

	@Test
	void 무료_메일이고_금융위_상호가_없으면_나라장터_상호를_쓴다() {
		when(g2b.lookup(BRN)).thenReturn(Optional.of(new G2bVendor("사이42", "www.naver.com")));

		AutoAffiliationResult result = verifier().verify(BRN, "sample-282a6191@example.invalid");

		assertThat(result.reason()).isEqualTo(AutoResultReason.FREE_EMAIL);
		assertThat(result.officialCompanyName()).isEqualTo("사이42");
		assertThat(sourceOutcomes(result)).isEmpty();
	}

	@Test
	void 금융위에서_일치하면_나라장터를_부르지_않는다() {
		when(fsc.lookup(BRN)).thenReturn(Optional.of(new FscCorpOutline("(주)사이42", "www.sai42.co.kr", "00000001")));

		AutoAffiliationResult result = verifier().verify(BRN, "sample-bc94eaab@example.invalid");

		assertThat(result.reason()).isEqualTo(AutoResultReason.MATCHED);
		assertThat(result.homepageSource()).isEqualTo(HomepageSource.FSC);
		assertThat(result.homepageDomain()).isEqualTo("sai42.co.kr");
		assertThat(result.domainMatched()).isTrue();
		verify(g2b, never()).lookup(anyString());
	}

	@Test
	void 금융위에_홈페이지가_없으면_나라장터로_확인하고_공용_플랫폼은_제외한다() {
		when(fsc.lookup(BRN)).thenReturn(Optional.of(new FscCorpOutline("사이42", null, "00000001")));
		when(g2b.lookup(BRN)).thenReturn(Optional.of(new G2bVendor("사이42", "http://sai42.aiibook.net/")));

		AutoAffiliationResult result = verifier().verify(BRN, "sample-e4c90522@example.invalid");

		assertThat(result.reason()).isEqualTo(AutoResultReason.HOMEPAGE_NOT_FOUND);
		assertThat(sourceOutcomes(result)).containsExactly("FSC:NOT_FOUND", "G2B:PLATFORM");

		when(g2b.lookup(BRN)).thenReturn(Optional.of(new G2bVendor("사이42", "www.sai42.co.kr")));
		AutoAffiliationResult matched = verifier().verify(BRN, "sample-e4c90522@example.invalid");
		assertThat(matched.reason()).isEqualTo(AutoResultReason.MATCHED);
		assertThat(matched.homepageSource()).isEqualTo(HomepageSource.G2B);
		assertThat(sourceOutcomes(matched)).containsExactly("FSC:NOT_FOUND", "G2B:MATCHED");
	}

	@Test
	void 홈페이지는_찾았지만_모두_다르면_DOMAIN_MISMATCH다() {
		when(fsc.lookup(BRN)).thenReturn(Optional.of(new FscCorpOutline("네이버(주)", "www.navercorp.com", null)));
		when(g2b.lookup(BRN)).thenReturn(Optional.empty());

		AutoAffiliationResult result = verifier().verify(BRN, "sample-e4c90522@example.invalid");

		assertThat(result.reason()).isEqualTo(AutoResultReason.DOMAIN_MISMATCH);
		assertThat(result.homepageSource()).isEqualTo(HomepageSource.FSC);
		assertThat(result.domainMatched()).isFalse();
		assertThat(sourceOutcomes(result)).containsExactly("FSC:MISMATCHED", "G2B:NOT_FOUND");
	}

	@Test
	void 어느_출처에도_홈페이지가_없으면_HOMEPAGE_NOT_FOUND다() {
		when(fsc.lookup(BRN)).thenReturn(Optional.empty());
		when(g2b.lookup(BRN)).thenReturn(Optional.empty());

		assertThat(verifier().verify(BRN, "sample-e4c90522@example.invalid").reason())
			.isEqualTo(AutoResultReason.HOMEPAGE_NOT_FOUND);
	}

	@Test
	void 조회가_실패한_출처가_있고_일치가_없으면_API_ERROR다() {
		when(fsc.lookup(BRN)).thenThrow(new ExternalLookupException("FSC", "TRANSPORT_ERROR"));
		when(g2b.lookup(BRN)).thenReturn(Optional.of(new G2bVendor("사이42", "www.other.co.kr")));

		AutoAffiliationResult result = verifier().verify(BRN, "sample-e4c90522@example.invalid");

		assertThat(result.reason()).isEqualTo(AutoResultReason.API_ERROR);
		assertThat(result.domainMatched()).isNull();
	}

	@Test
	void 전체_시간_상한을_넘으면_남은_출처를_부르지_않는다() {
		StepClock clock = new StepClock(Duration.ofSeconds(7));
		when(fsc.lookup(BRN)).thenReturn(Optional.of(new FscCorpOutline("사이42", null, "00000001")));

		AutoAffiliationResult result = verifier(clock).verify(BRN, "sample-e4c90522@example.invalid");

		assertThat(result.reason()).isEqualTo(AutoResultReason.API_ERROR);
		assertThat(sourceOutcomes(result)).containsExactly("FSC:NOT_FOUND", "G2B:SKIPPED_TIME_BUDGET");
		verify(g2b, never()).lookup(anyString());
	}

	@Test
	void 앞_단계는_금융위까지만_부르고_나라장터는_뒤_단계에서_한_번만_부른다() {
		when(fsc.lookup(BRN)).thenReturn(Optional.of(new FscCorpOutline("사이42", null, null)));
		when(g2b.lookup(BRN)).thenReturn(Optional.of(new G2bVendor("사이42", "www.sai42.co.kr")));
		AutoAffiliationVerifier verifier = verifier();

		PendingVerification pending = verifier.begin(BRN, "sample-e4c90522@example.invalid");
		verify(fsc).lookup(BRN);
		verify(g2b, never()).lookup(anyString());

		verifier.continueLookup(pending);
		verifier.continueLookup(pending);
		AutoAffiliationResult result = verifier.complete(pending);

		verify(g2b, times(1)).lookup(BRN);
		assertThat(result.reason()).isEqualTo(AutoResultReason.MATCHED);
		assertThat(result).isEqualTo(verifier.verify(BRN, "sample-e4c90522@example.invalid"));
	}

	@Test
	void 조회_근거에_정책_버전과_출처별_결과를_남긴다() {
		when(fsc.lookup(BRN)).thenReturn(Optional.of(new FscCorpOutline("사이42", "sai42.co.kr", null)));

		Map<String, Object> basis = verifier().verify(BRN, "sample-e4c90522@example.invalid").basis();

		assertThat(basis).containsEntry("policyVersion", "etld1-v1").containsEntry("emailDomain", "sai42.co.kr")
			.containsEntry("ntsStatusCode", "01").containsKey("checkedAt");
	}

	@Test
	void 국세청만_확인하면_홈페이지를_조회하지_않는다() {
		AutoAffiliationResult result = verifier().verifyBusinessOnly(BRN);

		assertThat(result.isBusinessActive()).isTrue();
		assertThat(result.ntsStatusCode()).isEqualTo("01");
		assertThat(result.homepageChecked()).isFalse();
		verify(fsc, never()).lookup(anyString());
		verify(g2b, never()).lookup(anyString());

		when(nts.lookup(BRN)).thenReturn(new NtsBusinessStatus("02", "휴업자", null));
		assertThat(verifier().verifyBusinessOnly(BRN).businessCheck()).isEqualTo(BusinessCheck.NOT_ACTIVE);
	}

	@Test
	void 이메일_등록_도메인을_확인된_홈페이지_도메인과_비교한다() {
		assertThat(verifier().sameRegistrableDomain("sample-65fa7e7e@example.invalid", "sai42.co.kr")).isTrue();
		assertThat(verifier().sameRegistrableDomain("sample-0306e317@example.invalid", "sai42.co.kr")).isFalse();
		assertThat(verifier().sameRegistrableDomain("sample-07a88e63@example.invalid", null)).isFalse();
	}

	@SuppressWarnings("unchecked")
	private static List<String> sourceOutcomes(AutoAffiliationResult result) {
		return ((List<Map<String, Object>>) result.basis().get("sources")).stream()
			.map(attempt -> attempt.get("source") + ":" + attempt.get("outcome"))
			.toList();
	}

	private AutoAffiliationVerifier verifier() {
		return verifier(Clock.fixed(Instant.parse("2026-10-28T06:00:00Z"), ZoneOffset.UTC));
	}

	private AutoAffiliationVerifier verifier(Clock clock) {
		AffiliationProperties properties = new AffiliationProperties(Duration.ofSeconds(13), "etld1-v1",
			List.of("naver.com", "gmail.com"), List.of("aiibook.net", "tistory.com"));
		return new AutoAffiliationVerifier(nts, fsc, g2b, new DomainMatcher(properties), properties, clock);
	}

	/**
	 * instant()를 부를 때마다 정해진 만큼 흐르는 시계(외부 호출이 오래 걸린 상황).
	 */
	private static final class StepClock extends Clock {

		private final Duration step;
		private Instant now = Instant.parse("2026-10-28T06:00:00Z");

		StepClock(Duration step) {
			this.step = step;
		}

		@Override
		public ZoneId getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}

		@Override
		public Instant instant() {
			Instant current = now;
			now = now.plus(step);
			return current;
		}
	}
}
