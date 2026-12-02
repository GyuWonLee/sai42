package a509.sai42.auth.session;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;

import a509.sai42.auth.session.LoginSessionStore.IssuedSession;
import a509.sai42.auth.session.LoginSessionStore.Rotation;
import a509.sai42.auth.session.LoginSessionStore.RotationOutcome;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.MutableClock;

/**
 * 로그인 세션 저장소(ERD 11.5): 세션 Hash·목록, 5기기 제한, refresh 회전·재사용 감지, 폐기. Testcontainers Redis 사용.
 */
@IntegrationTest
@Import(MutableClock.Config.class)
class LoginSessionStoreTest {

	@Autowired
	LoginSessionStore store;

	@Autowired
	StringRedisTemplate redis;

	@Autowired
	MutableClock clock;

	private UUID userId;

	@BeforeEach
	void setUp() {
		clock.reset();
		userId = UUID.randomUUID();
	}

	@Test
	void 로그인하면_세션_Hash와_목록을_만들고_refresh_원문은_저장하지_않는다() {
		IssuedSession issued = store.create(userId);
		RefreshToken token = issued.refreshToken();

		String key = store.sessionKey(userId, token.sessionId());
		assertThat(key).isEqualTo("sai42:test:v1:auth:g1:{u:" + userId + "}:session:" + token.sessionId());
		Map<Object, Object> session = redis.opsForHash().entries(key);
		assertThat(session).containsEntry("schemaVersion", "1").containsEntry("userId", userId.toString())
			.containsEntry("sid", token.sessionId()).containsEntry("currentRefreshDigest", token.digest())
			.containsEntry("rotationNo", "0").containsEntry("authGeneration", "g1")
			.containsEntry("absoluteExpiresAt", Long.toString(issued.absoluteExpiresAt().toEpochMilli()));
		String secret = token.value().substring(token.value().lastIndexOf('.') + 1);
		assertThat(session.values()).noneMatch(value -> ((String)value).contains(secret));
		assertThat(issued.absoluteExpiresAt())
			.isEqualTo(clock.instant().plus(Duration.ofDays(14)).truncatedTo(ChronoUnit.MILLIS));
		assertThat(redis.opsForZSet().range(store.sessionsKey(userId), 0, -1)).containsExactly(token.sessionId());
		assertThat(redis.getExpire(key)).isPositive();
		assertThat(redis.getExpire(store.sessionsKey(userId))).isPositive();
	}

	@Test
	void 회전하면_같은_세션의_새_토큰이_되고_절대_수명은_늘지_않는다() {
		IssuedSession issued = store.create(userId);
		clock.advance(Duration.ofHours(1));

		Rotation rotation = store.rotate(issued.refreshToken());

		assertThat(rotation.rotated()).isTrue();
		assertThat(rotation.refreshToken().sessionId()).isEqualTo(issued.refreshToken().sessionId());
		assertThat(rotation.refreshToken().value()).isNotEqualTo(issued.refreshToken().value());
		assertThat(rotation.absoluteExpiresAt()).isEqualTo(issued.absoluteExpiresAt());
		assertThat(redis.opsForHash().get(store.sessionKey(userId, issued.refreshToken().sessionId()), "rotationNo"))
			.isEqualTo("1");
		assertThat(store.rotate(rotation.refreshToken()).rotated()).isTrue();
	}

	@Test
	void 유예가_지난_뒤_과거_refresh가_다시_오면_재사용으로_보고_세션을_폐기한다() {
		RefreshToken first = store.create(userId).refreshToken();
		RefreshToken second = store.rotate(first).refreshToken();
		clock.advance(Duration.ofSeconds(21));

		assertThat(store.rotate(first).outcome()).isEqualTo(RotationOutcome.REUSED);
		// 세션이 폐기되어 최신 토큰도 쓸 수 없다
		assertThat(store.rotate(second).outcome()).isEqualTo(RotationOutcome.NOT_FOUND);
		assertThat(redis.hasKey(store.sessionKey(userId, first.sessionId()))).isFalse();
		assertThat(redis.opsForZSet().size(store.sessionsKey(userId))).isZero();
	}

	@Test
	void 유예_안에_직전_refresh가_오면_같은_토큰을_다시_주고_세션을_유지한다() {
		IssuedSession issued = store.create(userId);
		RefreshToken first = issued.refreshToken();
		RefreshToken second = store.rotate(first).refreshToken();
		clock.advance(Duration.ofSeconds(19));

		Rotation again = store.rotate(first);

		assertThat(again.outcome()).isEqualTo(RotationOutcome.REISSUED);
		assertThat(again.refreshToken().value()).isEqualTo(second.value());
		assertThat(again.absoluteExpiresAt()).isEqualTo(issued.absoluteExpiresAt());
		// 다시 줘도 바꾸지 않는다: 회전 수 그대로, 다시 받은 토큰이 현재 토큰
		assertThat(redis.opsForHash().get(store.sessionKey(userId, first.sessionId()), "rotationNo")).isEqualTo("1");
		Map<Object, Object> session = redis.opsForHash().entries(store.sessionKey(userId, first.sessionId()));
		for (RefreshToken token : List.of(first, second)) {
			String secret = token.value().substring(token.value().lastIndexOf('.') + 1);
			assertThat(session.values()).noneMatch(value -> ((String)value).contains(secret));
		}
		assertThat(store.rotate(again.refreshToken()).outcome()).isEqualTo(RotationOutcome.ROTATED);
	}

	@Test
	void 두_단계_이전_refresh는_유예_안이어도_재사용이다() {
		RefreshToken first = store.create(userId).refreshToken();
		RefreshToken second = store.rotate(first).refreshToken();
		store.rotate(second);

		assertThat(store.rotate(first).outcome()).isEqualTo(RotationOutcome.REUSED);
		assertThat(redis.hasKey(store.sessionKey(userId, first.sessionId()))).isFalse();
	}

	@Test
	void 같은_refresh로_동시에_회전하면_모두_같은_토큰을_받는다() throws Exception {
		RefreshToken token = store.create(userId).refreshToken();
		CountDownLatch start = new CountDownLatch(1);
		List<CompletableFuture<Rotation>> calls = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			calls.add(CompletableFuture.supplyAsync(() -> {
				await(start);
				return store.rotate(token);
			}));
		}
		start.countDown();

		List<Rotation> rotations = calls.stream().map(CompletableFuture::join).toList();
		assertThat(rotations).allMatch(Rotation::rotated);
		assertThat(rotations).filteredOn(rotation -> rotation.outcome() == RotationOutcome.ROTATED).hasSize(1);
		assertThat(rotations.stream().map(rotation -> rotation.refreshToken().value()).distinct()).hasSize(1);
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void 여섯_번째_로그인은_가장_오래된_세션을_폐기하고_밀어낸_세션을_로그로_남긴다(CapturedOutput output) {
		List<RefreshToken> tokens = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			tokens.add(store.create(userId).refreshToken());
			clock.advance(Duration.ofSeconds(1));
		}

		Set<String> active = redis.opsForZSet().range(store.sessionsKey(userId), 0, -1);
		assertThat(active).hasSize(5).doesNotContain(tokens.getFirst().sessionId());
		assertThat(store.rotate(tokens.getFirst()).outcome()).isEqualTo(RotationOutcome.NOT_FOUND);
		assertThat(store.rotate(tokens.get(1)).rotated()).isTrue();
		String evicted = tokens.getFirst().sessionId();
		assertThat(output.getOut())
			.contains("세션 한도로 이전 세션 밀어냄 userId=" + userId + " evicted=1 sids=[" + evicted.substring(0, 8)
				+ "] max=5")
			.doesNotContain(evicted);
	}

	@Test
	void 만료된_세션은_목록에서_빼고_기기_수에_세지_않는다() {
		RefreshToken old = store.create(userId).refreshToken();
		clock.advance(Duration.ofDays(15));
		for (int i = 0; i < 5; i++) {
			store.create(userId);
		}

		assertThat(redis.opsForZSet().size(store.sessionsKey(userId))).isEqualTo(5);
		assertThat(store.rotate(old).outcome()).isEqualTo(RotationOutcome.EXPIRED);
	}

	@Test
	void 절대_수명이_지난_refresh는_EXPIRED이고_세션을_지운다() {
		RefreshToken token = store.create(userId).refreshToken();
		clock.advance(Duration.ofDays(14));

		assertThat(store.rotate(token).outcome()).isEqualTo(RotationOutcome.EXPIRED);
		assertThat(redis.hasKey(store.sessionKey(userId, token.sessionId()))).isFalse();
	}

	@Test
	void 없는_세션을_가리키는_토큰은_다른_세션을_지우지_않는다() {
		RefreshToken real = store.create(userId).refreshToken();
		RefreshToken forged = RefreshToken.issue(userId);

		assertThat(store.rotate(forged).outcome()).isEqualTo(RotationOutcome.NOT_FOUND);
		assertThat(store.revoke(forged)).isFalse();
		assertThat(store.rotate(real).rotated()).isTrue();
	}

	@Test
	void 다른_사용자_ID로_바꾼_토큰은_세션을_찾지_못한다() {
		RefreshToken real = store.create(userId).refreshToken();
		RefreshToken swapped = RefreshToken.parse(real.value().replace(userId.toString(), UUID.randomUUID().toString()))
			.orElseThrow();

		assertThat(store.rotate(swapped).outcome()).isEqualTo(RotationOutcome.NOT_FOUND);
		assertThat(store.rotate(real).rotated()).isTrue();
	}

	@Test
	void 유예_안의_직전_refresh로_로그아웃해도_세션을_지운다() {
		RefreshToken first = store.create(userId).refreshToken();
		RefreshToken current = store.rotate(first).refreshToken();

		store.revoke(first);

		assertThat(redis.hasKey(store.sessionKey(userId, current.sessionId()))).isFalse();
		assertThat(redis.opsForZSet().size(store.sessionsKey(userId))).isZero();
	}

	@Test
	void 로그아웃은_현재_refresh일_때만_세션을_지우고_반복해도_된다() {
		RefreshToken first = store.create(userId).refreshToken();
		RefreshToken current = store.rotate(first).refreshToken();
		clock.advance(Duration.ofSeconds(21));

		assertThat(store.revoke(first)).isFalse();
		assertThat(redis.hasKey(store.sessionKey(userId, current.sessionId()))).isTrue();

		assertThat(store.revoke(current)).isTrue();
		assertThat(store.revoke(current)).isFalse();
		assertThat(redis.hasKey(store.sessionKey(userId, current.sessionId()))).isFalse();
		assertThat(redis.opsForZSet().size(store.sessionsKey(userId))).isZero();
	}

	@Test
	void 사용자의_세션을_모두_폐기할_수_있다() {
		RefreshToken a = store.create(userId).refreshToken();
		RefreshToken b = store.create(userId).refreshToken();

		store.revokeAll(userId);

		assertThat(store.rotate(a).outcome()).isEqualTo(RotationOutcome.NOT_FOUND);
		assertThat(store.rotate(b).outcome()).isEqualTo(RotationOutcome.NOT_FOUND);
	}

	@Test
	void 읽은_뒤_목록이_바뀌었으면_쓰지_않고_RETRY를_돌려준다() {
		store.create(userId);
		long now = clock.millis();

		String outcome = store.tryCreate(RefreshToken.issue(userId), List.of(), now, now + 1000);

		assertThat(outcome).isEqualTo("RETRY");
		assertThat(redis.opsForZSet().size(store.sessionsKey(userId))).isEqualTo(1);
	}

	@Test
	void refresh_토큰_형식이_틀리면_파싱하지_않는다() {
		String valid = RefreshToken.issue(userId).value();

		assertThat(RefreshToken.parse(valid)).isPresent();
		assertThat(RefreshToken.parse(null)).isEmpty();
		assertThat(RefreshToken.parse("v2" + valid.substring(2))).isEmpty();
		assertThat(RefreshToken.parse(valid + "x")).isEmpty();
		assertThat(RefreshToken.parse("v1.not-a-uuid.abc.def")).isEmpty();
		assertThat(RefreshToken.issue(userId).toString()).doesNotContain(valid.substring(valid.lastIndexOf('.') + 1));
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}
}
