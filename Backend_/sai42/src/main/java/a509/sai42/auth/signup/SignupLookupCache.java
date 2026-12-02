package a509.sai42.auth.signup;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import a509.sai42.auth.AuthProperties;
import a509.sai42.company.affiliation.AutoAffiliationVerifier;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.BusinessCheck;
import a509.sai42.company.affiliation.AutoAffiliationVerifier.PendingVerification;

/**
 * 사업자 확인(6.3)에서 시작한 자동 소속 확인을 가입(6.2)이 이어 쓰도록 서버 메모리에 잠시 둔다.
 * <ul>
 *   <li>6.3이 국세청·금융위까지 조회한 결과를 넣고 나라장터 조회를 백그라운드로 시작한다</li>
 *   <li>같은 challenge·사업자번호·이메일로 6.3을 다시 부르면(기업명을 고쳐 다시 확인 등) 외부 조회 없이 이 결과를 쓴다.
 *       조회 결과(국세청 상태·상호·홈페이지)는 입력한 기업명과 관계없다</li>
 *   <li>가입은 이 결과(국세청 상태 포함)를 꺼내 남은 나라장터 조회만 기다린다</li>
 *   <li>결과가 없으면(서버 재시작·만료·6.3 생략·실행기 가득 참) 가입이 처음부터 조회한다. 그래서 보관 여부는
 *       결과를 바꾸지 않고 기다리는 시간만 줄인다. 서버를 여러 대로 늘려도 다른 서버로 간 가입은 다시 조회할 뿐이다</li>
 *   <li>보관 시간은 인증 증명 유효 시간(proof-ttl, 10분)이다. 증명이 만료되면 가입 자체가 안 되므로 그보다 오래 둘
 *       이유가 없다는 상한이며, 가입에 성공하면 바로 지운다. 개수 상한을 넘으면 새로 넣지 않는다</li>
 *   <li>계속사업자인 결과만 보관한다. 휴·폐업은 가입으로 이어지지 않아 보관할 이득이 없고(다시 확인하면 새로 조회해
 *       휴업이 끝난 경우도 바로 반영), 조회 실패(502)는 다시 시도해야 한다</li>
 * </ul>
 */
@Component
public class SignupLookupCache implements DisposableBean {

	private static final Logger log = LoggerFactory.getLogger(SignupLookupCache.class);
	static final int MAX_ENTRIES = 10_000;

	private final Map<Key, Entry> entries = new ConcurrentHashMap<>();
	private final AutoAffiliationVerifier verifier;
	private final Duration ttl;
	private final Clock clock;
	private final ThreadPoolExecutor executor;

	@Autowired
	public SignupLookupCache(AutoAffiliationVerifier verifier, AuthProperties properties, Clock clock) {
		this(verifier, properties.emailVerification().proofTtl(), clock);
	}

	SignupLookupCache(AutoAffiliationVerifier verifier, Duration ttl, Clock clock) {
		this.verifier = verifier;
		this.ttl = ttl;
		this.clock = clock;
		AtomicInteger sequence = new AtomicInteger();
		// 나라장터 한 건 조회(최대 수 초)만 하므로 작게 둔다. 대기열이 차면 백그라운드 없이 가입 때 조회한다
		this.executor = new ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(100), runnable -> {
			Thread thread = new Thread(runnable, "signup-lookup-" + sequence.incrementAndGet());
			thread.setDaemon(true);
			return thread;
		});
	}

	/**
	 * 보관된 결과가 있으면 그대로 돌려주고, 없으면 앞 단계(begin)를 조회해 넣은 뒤 나라장터 조회를 백그라운드로 시작한다.
	 *
	 * @param normalizedEmail 정규화한 가입 이메일(가입 때 같은 이메일인지 다시 본다)
	 * @param begin           앞 단계 조회(국세청·금융위)
	 */
	PendingVerification findOrBegin(UUID challengeId, String businessRegistrationNo, String normalizedEmail,
		Supplier<PendingVerification> begin) {
		Optional<PendingVerification> cached = find(challengeId, businessRegistrationNo, normalizedEmail);
		if (cached.isPresent()) {
			return cached.get();
		}
		PendingVerification pending = begin.get();
		if (pending.businessCheck() == BusinessCheck.ACTIVE) {
			put(challengeId, businessRegistrationNo, normalizedEmail, pending);
		}
		return pending;
	}

	private void put(UUID challengeId, String businessRegistrationNo, String normalizedEmail,
		PendingVerification pending) {
		Instant now = clock.instant();
		if (entries.size() >= MAX_ENTRIES) {
			// 가입을 끝낸 결과는 remove로 지우므로 버려진 결과만 쌓인다. 상한에 닿았을 때만 만료분을 정리한다
			entries.values().removeIf(entry -> entry.isExpired(now));
		}
		if (entries.size() >= MAX_ENTRIES) {
			log.warn("가입 사전 조회 보관 상한({})에 걸려 보관하지 않습니다. 가입 때 다시 조회합니다.", MAX_ENTRIES);
			return;
		}
		entries.put(new Key(challengeId, businessRegistrationNo), new Entry(normalizedEmail, pending, now.plus(ttl)));
		try {
			executor.execute(() -> verifier.continueLookup(pending));
		} catch (RejectedExecutionException e) {
			// 가입이 complete를 부를 때 나라장터를 조회한다
			log.warn("가입 사전 조회 실행기가 가득 차 나라장터 조회를 가입 때로 미룹니다.");
		}
	}

	/**
	 * 같은 challenge·사업자번호·이메일로 넣은 결과. 만료됐거나 없으면 빈 값.
	 */
	Optional<PendingVerification> find(UUID challengeId, String businessRegistrationNo, String normalizedEmail) {
		Entry entry = entries.get(new Key(challengeId, businessRegistrationNo));
		if (entry == null || entry.isExpired(clock.instant()) || !entry.normalizedEmail().equals(normalizedEmail)) {
			return Optional.empty();
		}
		return Optional.of(entry.pending());
	}

	/**
	 * 가입을 마쳐 더 쓸 일이 없는 결과를 지운다.
	 */
	void remove(UUID challengeId, String businessRegistrationNo) {
		entries.remove(new Key(challengeId, businessRegistrationNo));
	}

	@Override
	public void destroy() {
		executor.shutdownNow();
	}

	private record Key(UUID challengeId, String businessRegistrationNo) {
	}

	private record Entry(String normalizedEmail, PendingVerification pending, Instant expiresAt) {

		boolean isExpired(Instant now) {
			return !now.isBefore(expiresAt);
		}
	}
}
