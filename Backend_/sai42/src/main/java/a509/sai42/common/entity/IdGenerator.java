package a509.sai42.common.entity;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 앱 발급 PK(ERD 2.1: DB DEFAULT 없음). 시간순으로 정렬되는 UUID v7(RFC 9562)을 만든다.
 * 저장 전에 ID를 알 수 있어 outbox id(=dispatchRequestId)처럼 응답에 먼저 써야 하는 값에도 쓴다.
 * <p>
 * 같은 서버(JVM)에서는 나중에 만든 ID가 항상 크다(RFC 9562 6.2 단조 증가). 앞 48비트 밀리초와 다음 12비트를 한 값으로 보고,
 * 새 값이 직전 값보다 크지 않으면(같은 밀리초, 시계가 뒤로 감) 직전 값 + 1을 쓴다. 한 밀리초에 4,096개를 넘으면 다음 밀리초를
 * 앞당겨 쓴다. 서버끼리의 순서는 밀리초 단위까지만 보장한다. 나머지 62비트는 매번 새 난수다.
 */
public final class IdGenerator {

	private static final Sequence DEFAULT = new Sequence(Clock.systemUTC());

	private IdGenerator() {
	}

	public static UUID newId() {
		return DEFAULT.next();
	}

	/**
	 * 직전 값을 기억하는 발급기. 서비스는 하나({@link #newId()})를 함께 쓰고, 테스트는 시계를 정해 따로 만든다.
	 */
	static final class Sequence {

		private static final SecureRandom RANDOM = new SecureRandom();
		private static final long MILLIS_MASK = 0xFFFF_FFFF_FFFFL;
		private static final long RAND_A_MASK = 0xFFFL;

		private final Clock clock;
		// 직전에 쓴 (48비트 밀리초 << 12 | 12비트) 값
		private final AtomicLong last = new AtomicLong(Long.MIN_VALUE);

		Sequence(Clock clock) {
			this.clock = clock;
		}

		UUID next() {
			byte[] random = new byte[10];
			RANDOM.nextBytes(random);
			long candidate = ((clock.millis() & MILLIS_MASK) << 12)
				| (((random[0] & 0x0FL) << 8) | (random[1] & 0xFFL));
			long timeAndRandA = last.updateAndGet(previous -> candidate > previous ? candidate : previous + 1);

			// 상위 64비트: 48비트 unix ms | 4비트 버전(7) | 12비트(난수, 같은 밀리초면 1씩 증가)
			long msb = ((timeAndRandA >>> 12) & MILLIS_MASK) << 16;
			msb |= 0x7000L;
			msb |= timeAndRandA & RAND_A_MASK;

			// 하위 64비트: 2비트 variant(10) | 62비트 난수
			long lsb = 0;
			for (int i = 2; i < 10; i++) {
				lsb = (lsb << 8) | (random[i] & 0xFFL);
			}
			lsb = (lsb & 0x3FFF_FFFF_FFFF_FFFFL) | 0x8000_0000_0000_0000L;
			return new UUID(msb, lsb);
		}
	}
}
