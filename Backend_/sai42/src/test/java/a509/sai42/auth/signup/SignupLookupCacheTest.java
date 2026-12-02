package a509.sai42.auth.signup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import a509.sai42.company.affiliation.AutoAffiliationVerifier;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.BusinessCheck;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.PendingVerification;
import a509.sai42.support.MutableClock;

/**
 * 가입 사전 조회 보관: 같은 challenge·사업자번호·이메일만 꺼내고, 유효 시간이 지나면 버리며, 넣을 때 나라장터 단계를 시작한다.
 */
class SignupLookupCacheTest {

	private static final String BRN = "1234567890";
	private static final String EMAIL = "sample-e4c90522@example.invalid";

	private final AutoAffiliationVerifier verifier = mock(AutoAffiliationVerifier.class);
	private final MutableClock clock = new MutableClock();
	private final SignupLookupCache cache = new SignupLookupCache(verifier, Duration.ofMinutes(10), clock);

	@AfterEach
	void shutdown() {
		cache.destroy();
	}

	@Test
	void 처음엔_조회해_넣고_나라장터_단계를_시작하며_다시_부르면_조회하지_않고_같은_결과를_준다() {
		UUID challengeId = UUID.randomUUID();
		PendingVerification pending = active();
		AtomicInteger begins = new AtomicInteger();

		assertThat(cache.findOrBegin(challengeId, BRN, EMAIL, () -> {
			begins.incrementAndGet();
			return pending;
		})).isSameAs(pending);
		assertThat(cache.findOrBegin(challengeId, BRN, EMAIL, () -> {
			begins.incrementAndGet();
			return active();
		})).isSameAs(pending);

		assertThat(begins).hasValue(1);
		verify(verifier, timeout(2_000).times(1)).continueLookup(pending);
		assertThat(cache.find(challengeId, BRN, EMAIL)).containsSame(pending);
		assertThat(cache.find(challengeId, BRN, "sample-353ee536@example.invalid")).isEmpty();
		assertThat(cache.find(challengeId, "1111111111", EMAIL)).isEmpty();
		assertThat(cache.find(UUID.randomUUID(), BRN, EMAIL)).isEmpty();

		cache.remove(challengeId, BRN);
		assertThat(cache.find(challengeId, BRN, EMAIL)).isEmpty();
	}

	@Test
	void 유효_시간이_지나면_꺼내지_않는다() {
		UUID challengeId = UUID.randomUUID();
		cache.findOrBegin(challengeId, BRN, EMAIL, SignupLookupCacheTest::active);

		clock.advance(Duration.ofMinutes(10).minusSeconds(1));
		assertThat(cache.find(challengeId, BRN, EMAIL)).isPresent();
		clock.advance(Duration.ofSeconds(1));
		assertThat(cache.find(challengeId, BRN, EMAIL)).isEmpty();
	}

	@Test
	void 계속사업자가_아니거나_국세청_조회가_실패하면_보관하지_않는다() {
		for (BusinessCheck check : new BusinessCheck[] {BusinessCheck.NOT_ACTIVE, BusinessCheck.LOOKUP_FAILED}) {
			UUID challengeId = UUID.randomUUID();
			PendingVerification pending = mock(PendingVerification.class);
			when(pending.businessCheck()).thenReturn(check);

			cache.findOrBegin(challengeId, BRN, EMAIL, () -> pending);

			assertThat(cache.find(challengeId, BRN, EMAIL)).isEmpty();
		}
	}

	private static PendingVerification active() {
		PendingVerification pending = mock(PendingVerification.class);
		when(pending.businessCheck()).thenReturn(BusinessCheck.ACTIVE);
		return pending;
	}
}
