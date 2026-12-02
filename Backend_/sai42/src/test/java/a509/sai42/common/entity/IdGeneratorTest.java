package a509.sai42.common.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/**
 * UUID v7 발급. 시각을 정하는 경우는 서비스 공용 발급기와 섞이지 않게 발급기를 따로 만든다.
 * 크기 비교는 PostgreSQL uuid 정렬과 같은 문자열(16진수) 순서로 한다.
 */
class IdGeneratorTest {

	@Test
	void UUID_v7_형식이다() {
		UUID id = IdGenerator.newId();

		assertThat(id.version()).isEqualTo(7);
		assertThat(id.variant()).isEqualTo(2);
	}

	@Test
	void 상위_48비트에_밀리초_시각을_담는다() {
		Instant now = Instant.parse("2026-10-26T07:00:00.123Z");

		UUID id = sequence(now).next();

		assertThat(id.getMostSignificantBits() >>> 16).isEqualTo(now.toEpochMilli());
	}

	@Test
	void 시각이_늦으면_문자열_정렬도_뒤에_온다() {
		SettableClock clock = new SettableClock(Instant.parse("2026-10-26T07:00:00Z"));
		IdGenerator.Sequence sequence = new IdGenerator.Sequence(clock);

		UUID earlier = sequence.next();
		clock.set(Instant.parse("2026-10-26T07:00:01Z"));
		UUID later = sequence.next();

		assertThat(earlier.toString()).isLessThan(later.toString());
	}

	@Test
	void 같은_시각에도_겹치지_않는다() {
		IdGenerator.Sequence sequence = sequence(Instant.now());
		Set<UUID> ids = new HashSet<>();
		for (int i = 0; i < 10_000; i++) {
			ids.add(sequence.next());
		}

		assertThat(ids).hasSize(10_000);
	}

	@Test
	void 같은_밀리초에_연달아_만들면_나중_것이_항상_크다() {
		IdGenerator.Sequence sequence = sequence(Instant.parse("2026-11-07T01:00:00.500Z"));

		List<String> ids = new ArrayList<>();
		for (int i = 0; i < 10_000; i++) {
			ids.add(sequence.next().toString());
		}

		// 한 밀리초 4,096개를 넘어 다음 밀리초를 앞당겨 써도 계속 커지고 형식은 그대로다
		assertThat(ids).isSorted().doesNotHaveDuplicates();
		assertThat(UUID.fromString(ids.getLast()).version()).isEqualTo(7);
		assertThat(UUID.fromString(ids.getLast()).variant()).isEqualTo(2);
	}

	@Test
	void 시계가_뒤로_가도_나중_것이_크다() {
		SettableClock clock = new SettableClock(Instant.parse("2026-11-07T01:00:01Z"));
		IdGenerator.Sequence sequence = new IdGenerator.Sequence(clock);

		UUID before = sequence.next();
		clock.set(Instant.parse("2026-11-07T01:00:00Z"));
		UUID after = sequence.next();

		assertThat(before.toString()).isLessThan(after.toString());
	}

	@Test
	void 밀리초가_바뀌면_다시_그_시각을_담는다() {
		SettableClock clock = new SettableClock(Instant.parse("2026-11-07T01:00:00.000Z"));
		IdGenerator.Sequence sequence = new IdGenerator.Sequence(clock);
		sequence.next();

		Instant later = Instant.parse("2026-11-07T01:00:00.010Z");
		clock.set(later);

		assertThat(sequence.next().getMostSignificantBits() >>> 16).isEqualTo(later.toEpochMilli());
	}

	@Test
	void 여러_스레드가_동시에_만들어도_겹치지_않고_스레드마다_커진다() throws Exception {
		IdGenerator.Sequence sequence = sequence(Instant.now());
		Set<UUID> all = ConcurrentHashMap.newKeySet();
		List<Future<Boolean>> results = new ArrayList<>();
		try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
			for (int t = 0; t < 8; t++) {
				results.add(executor.submit(() -> {
					List<String> mine = new ArrayList<>();
					for (int i = 0; i < 1_000; i++) {
						UUID id = sequence.next();
						all.add(id);
						mine.add(id.toString());
					}
					return mine.equals(mine.stream().sorted().toList());
				}));
			}
			for (Future<Boolean> result : results) {
				assertThat(result.get()).isTrue();
			}
		}

		assertThat(all).hasSize(8_000);
	}

	private static IdGenerator.Sequence sequence(Instant fixed) {
		return new IdGenerator.Sequence(Clock.fixed(fixed, ZoneOffset.UTC));
	}

	// 정한 시각에 멈춰 있다가 set으로만 바뀌는 시계(support.MutableClock은 실제 시각을 따라가 밀리초 비교가 흔들린다)
	private static final class SettableClock extends Clock {

		private final AtomicReference<Instant> now;

		SettableClock(Instant start) {
			this.now = new AtomicReference<>(start);
		}

		void set(Instant instant) {
			now.set(instant);
		}

		@Override
		public Instant instant() {
			return now.get();
		}

		@Override
		public ZoneOffset getZone() {
			return ZoneOffset.UTC;
		}

		@Override
		public Clock withZone(ZoneId zone) {
			return this;
		}
	}
}
