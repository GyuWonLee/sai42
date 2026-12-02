package a509.sai42.auth.session;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import a509.sai42.auth.AuthProperties;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.redis.RedisKeyspace;

/**
 * 로그인 세션 저장소(ERD 11.5). 세션 Hash와 사용자 세션 목록(ZSET)을 Lua로 원자 변경한다.
 * <ul>
 *   <li>세션: `auth:{generation}:{u:userId}:session:{sid}`, TTL = 로그인 + 14일(회전해도 연장 없음)</li>
 *   <li>목록: `auth:{generation}:{u:userId}:sessions`, member = sid, score = 절대 만료(ms)</li>
 * </ul>
 * 한 스크립트는 같은 사용자 hash tag 키만 받는다. 시각은 앱 Clock(ms)을 인자로 넘겨 판정한다.
 * Redis 장애는 503 TEMPORARILY_UNAVAILABLE로 바꾼다(세션 저장에 실패하면 토큰을 발급하지 않음).
 */
@Component
public class LoginSessionStore {

	private static final Logger log = LoggerFactory.getLogger(LoginSessionStore.class);
	private static final int MAX_CREATE_ATTEMPTS = 3;

	// 현재 목록을 그대로(점수 문자열 포함) 읽는다. 생성 스크립트가 같은 표현으로 비교한다.
	private static final RedisScript<List> SNAPSHOT = new DefaultRedisScript<>(
		"return redis.call('ZRANGE', KEYS[1], 0, -1, 'WITHSCORES')", List.class);

	/*
	 * KEYS[1] 목록, KEYS[2] 새 세션, KEYS[3..] 밀어낼 세션
	 * ARGV[1] 읽은 목록, [2] now, [3] sid, [4] userId, [5] digest, [6] 절대 만료, [7] generation, [8..] 밀어낼 sid
	 * 읽은 뒤 다른 로그인이 목록을 바꿨으면 RETRY(오래된 목록으로 기기 수를 넘기거나 엉뚱한 세션을 지우지 않음).
	 */
	private static final RedisScript<String> CREATE = new DefaultRedisScript<>("""
		local current = table.concat(redis.call('ZRANGE', KEYS[1], 0, -1, 'WITHSCORES'), ',')
		if current ~= ARGV[1] then
		  return 'RETRY'
		end
		redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', ARGV[2])
		for i = 3, #KEYS do
		  redis.call('DEL', KEYS[i])
		  redis.call('ZREM', KEYS[1], ARGV[i + 5])
		end
		redis.call('HSET', KEYS[2], 'schemaVersion', '1', 'userId', ARGV[4], 'sid', ARGV[3],
		  'currentRefreshDigest', ARGV[5], 'rotationNo', '0', 'createdAt', ARGV[2], 'rotatedAt', ARGV[2],
		  'absoluteExpiresAt', ARGV[6], 'authGeneration', ARGV[7])
		redis.call('PEXPIREAT', KEYS[2], ARGV[6])
		redis.call('ZADD', KEYS[1], ARGV[6], ARGV[3])
		local latest = redis.call('ZRANGE', KEYS[1], -1, -1, 'WITHSCORES')
		redis.call('PEXPIREAT', KEYS[1], latest[2])
		return 'OK'
		""", String.class);

	/*
	 * KEYS[1] 세션, KEYS[2] 목록 / ARGV[1] userId, [2] sid, [3] 제시한 digest, [4] 새 digest, [5] now, [6] 유예(ms)
	 * 세션이 없거나 위치가 다르면 아무것도 지우지 않는다. 현재 refresh면 교체하고 직전 digest·유예 기한을 남긴다.
	 * 유예 안에 직전 refresh가 오면 아무것도 바꾸지 않고 GRACE(현재 digest와 함께)를 돌려준다(호출자가 같은 다음 토큰을 다시 계산).
	 * 그 밖의 과거 refresh(유예 지남, 두 단계 이전)는 재사용으로 보고 세션을 폐기한다.
	 */
	private static final RedisScript<List> ROTATE = new DefaultRedisScript<>("""
		if redis.call('EXISTS', KEYS[1]) == 0 then
		  return {'NOT_FOUND'}
		end
		local f = redis.call('HMGET', KEYS[1], 'userId', 'sid', 'currentRefreshDigest', 'absoluteExpiresAt',
		  'previousRefreshDigest', 'graceUntil')
		if f[1] ~= ARGV[1] or f[2] ~= ARGV[2] then
		  return {'NOT_FOUND'}
		end
		local now = tonumber(ARGV[5])
		if tonumber(f[4]) <= now then
		  redis.call('DEL', KEYS[1])
		  redis.call('ZREM', KEYS[2], ARGV[2])
		  return {'EXPIRED'}
		end
		if f[3] == ARGV[3] then
		  redis.call('HSET', KEYS[1], 'currentRefreshDigest', ARGV[4], 'previousRefreshDigest', ARGV[3],
		    'graceUntil', tostring(now + tonumber(ARGV[6])), 'rotatedAt', ARGV[5])
		  redis.call('HINCRBY', KEYS[1], 'rotationNo', 1)
		  return {'OK', f[4]}
		end
		if f[5] == ARGV[3] and f[6] and now < tonumber(f[6]) then
		  return {'GRACE', f[4], f[3]}
		end
		redis.call('DEL', KEYS[1])
		redis.call('ZREM', KEYS[2], ARGV[2])
		return {'REUSED'}
		""", List.class);

	/*
	 * 로그아웃. 현재 refresh, 또는 유예 안의 직전 refresh일 때 지운다(늦게 온 탭의 로그아웃도 세션을 남기지 않게).
	 * 세션이 없어도 성공. KEYS[1] 세션, KEYS[2] 목록 / ARGV[1] userId, [2] sid, [3] digest, [4] now
	 */
	private static final RedisScript<Long> REVOKE_CURRENT = new DefaultRedisScript<>("""
		local f = redis.call('HMGET', KEYS[1], 'userId', 'sid', 'currentRefreshDigest', 'previousRefreshDigest',
		  'graceUntil')
		if f[1] ~= ARGV[1] or f[2] ~= ARGV[2] then
		  return 0
		end
		local previous = f[4] == ARGV[3] and f[5] and tonumber(ARGV[4]) < tonumber(f[5])
		if f[3] ~= ARGV[3] and not previous then
		  return 0
		end
		redis.call('DEL', KEYS[1])
		redis.call('ZREM', KEYS[2], ARGV[2])
		return 1
		""", Long.class);

	// 서버 판단으로 세션 하나를 폐기(refresh 시 계정 비활성 등). KEYS[1] 세션, KEYS[2] 목록 / ARGV[1] sid
	private static final RedisScript<Long> REVOKE_SESSION = new DefaultRedisScript<>("""
		redis.call('DEL', KEYS[1])
		redis.call('ZREM', KEYS[2], ARGV[1])
		return 1
		""", Long.class);

	// 회전 키 파생 라벨(EMAIL_VERIFICATION_SECRET에서 목적별로 HMAC 파생, AuthRateLimits와 같은 방식)
	private static final String ROTATION_KEY_LABEL = "sai42-refresh-rotation:v1";

	private final StringRedisTemplate redis;
	private final RedisKeyspace keyspace;
	private final AuthProperties.Session config;
	private final Clock clock;
	private final byte[] rotationKey;

	public LoginSessionStore(StringRedisTemplate redis, RedisKeyspace keyspace, AuthProperties properties,
		Clock clock) {
		this.redis = redis;
		this.keyspace = keyspace;
		this.config = properties.session();
		this.clock = clock;
		this.rotationKey = rotationKey(properties.emailVerification().secret());
	}

	private static byte[] rotationKey(String secret) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			return mac.doFinal(ROTATION_KEY_LABEL.getBytes(StandardCharsets.UTF_8));
		} catch (NoSuchAlgorithmException | InvalidKeyException e) {
			throw new IllegalStateException(e);
		}
	}

	/**
	 * 로그인 세션을 만든다. 계정당 세션이 최대 수를 넘으면 가장 오래된 세션부터 폐기한다.
	 */
	public IssuedSession create(UUID userId) {
		RefreshToken token = RefreshToken.issue(userId);
		long now = clock.millis();
		long absoluteExpiresAt = now + config.absoluteTtl().toMillis();
		for (int attempt = 1; attempt <= MAX_CREATE_ATTEMPTS; attempt++) {
			List<String> snapshot = strings(execute(SNAPSHOT, List.of(sessionsKey(userId))));
			if ("OK".equals(tryCreate(token, snapshot, now, absoluteExpiresAt))) {
				return new IssuedSession(token, Instant.ofEpochMilli(absoluteExpiresAt));
			}
		}
		log.warn("로그인 세션 목록이 계속 바뀌어 세션을 만들지 못했습니다. userId={}", userId);
		throw new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE);
	}

	/**
	 * 읽은 목록(snapshot)을 기준으로 한 번 시도한다. 목록이 그사이 바뀌었으면 RETRY.
	 */
	String tryCreate(RefreshToken token, List<String> snapshot, long now, long absoluteExpiresAt) {
		UUID userId = token.userId();
		List<String> alive = new ArrayList<>();
		for (int i = 0; i + 1 < snapshot.size(); i += 2) {
			if ((long)Double.parseDouble(snapshot.get(i + 1)) > now) {
				alive.add(snapshot.get(i));
			}
		}
		// 점수(만료) 오름차순 = 오래된 로그인부터. 새 세션 자리를 남기고 넘는 만큼 밀어낸다.
		List<String> evicted = alive.subList(0, Math.max(0, alive.size() - (config.maxSessions() - 1)));

		List<String> keys = new ArrayList<>();
		keys.add(sessionsKey(userId));
		keys.add(sessionKey(userId, token.sessionId()));
		evicted.forEach(sid -> keys.add(sessionKey(userId, sid)));
		List<String> args = new ArrayList<>(List.of(String.join(",", snapshot), Long.toString(now), token.sessionId(),
			userId.toString(), token.digest(), Long.toString(absoluteExpiresAt), config.generation()));
		args.addAll(evicted);
		String outcome = execute(CREATE, keys, args.toArray());
		if ("OK".equals(outcome) && !evicted.isEmpty()) {
			// 로그아웃 원인 확인용: 밀려난 세션은 그 뒤 refresh가 SESSION_NOT_FOUND로 거절된다(sid 앞부분으로 짝짓는다)
			log.info("세션 한도로 이전 세션 밀어냄 userId={} evicted={} sids={} max={}", userId, evicted.size(),
				evicted.stream().map(RefreshToken::shortSessionId).toList(), config.maxSessions());
		}
		return outcome;
	}

	/**
	 * refresh 회전. 성공하면 같은 세션의 새 토큰을 돌려준다. 유예 안에 직전 토큰이 오면 이미 발급한 것과 같은 토큰을 다시
	 * 돌려준다(REISSUED). 거절 사유는 응답에서 구분하지 않는다(401 REFRESH_TOKEN_INVALID).
	 */
	public Rotation rotate(RefreshToken presented) {
		RefreshToken next = presented.rotate(rotationKey);
		List<String> result = strings(execute(ROTATE, sessionKeys(presented), presented.userId().toString(),
			presented.sessionId(), presented.digest(), next.digest(), Long.toString(clock.millis()),
			Long.toString(config.refreshReuseGrace().toMillis())));
		String outcome = result.getFirst();
		if ("OK".equals(outcome)) {
			return new Rotation(RotationOutcome.ROTATED, next, Instant.ofEpochMilli(Long.parseLong(result.get(1))));
		}
		if ("GRACE".equals(outcome)) {
			// 직전 토큰에서 계산한 다음 토큰이 지금 세션의 토큰과 같을 때만 다시 준다(다르면 지우지 않고 거절)
			if (next.digest().equals(result.get(2))) {
				return new Rotation(RotationOutcome.REISSUED, next, Instant.ofEpochMilli(Long.parseLong(result.get(1))));
			}
			log.warn("유예 안의 직전 refresh였지만 다시 계산한 토큰이 현재 토큰과 달라 거절했습니다. userId={} sid={}",
				presented.userId(), presented.sessionId());
			return new Rotation(RotationOutcome.NOT_FOUND, null, null);
		}
		if ("REUSED".equals(outcome)) {
			log.warn("이미 회전된 refresh 토큰 재사용을 감지해 세션을 폐기했습니다. userId={} sid={}", presented.userId(),
				presented.sessionId());
		}
		return new Rotation(RotationOutcome.valueOf(outcome), null, null);
	}

	/**
	 * 로그아웃·로그인 전 정리. 현재 refresh(또는 유예 안의 직전 refresh)일 때만 세션을 지우며, 세션이 없거나 과거 토큰이어도
	 * 예외 없이 끝난다.
	 *
	 * @return 세션을 지웠으면 true
	 */
	public boolean revoke(RefreshToken presented) {
		Long removed = execute(REVOKE_CURRENT, sessionKeys(presented), presented.userId().toString(),
			presented.sessionId(), presented.digest(), Long.toString(clock.millis()));
		return removed != null && removed == 1L;
	}

	/**
	 * 서버 판단으로 세션 하나를 폐기한다(refresh 시 계정이 비활성인 경우 등).
	 */
	public void revokeSession(UUID userId, String sessionId) {
		execute(REVOKE_SESSION, List.of(sessionKey(userId, sessionId), sessionsKey(userId)), sessionId);
	}

	/**
	 * 사용자의 현재 세대 세션을 모두 폐기한다(회원 탈퇴 등). 목록에 없는 세션은 TTL로 사라진다.
	 */
	public void revokeAll(UUID userId) {
		revokeAllExcept(userId, null);
	}

	/**
	 * 지금 쓰는 세션 하나만 남기고 모두 폐기한다(비밀번호 변경). 남길 세션이 null이면 모두 폐기한다.
	 *
	 * @param keepSessionId 요청한 access 토큰의 세션 ID(sid)
	 */
	public void revokeAllExcept(UUID userId, String keepSessionId) {
		List<String> snapshot = strings(execute(SNAPSHOT, List.of(sessionsKey(userId))));
		for (int i = 0; i < snapshot.size(); i += 2) {
			if (!snapshot.get(i).equals(keepSessionId)) {
				revokeSession(userId, snapshot.get(i));
			}
		}
	}

	String sessionKey(UUID userId, String sessionId) {
		return keyspace.key("auth:" + config.generation() + ":{u:" + userId + "}:session:" + sessionId);
	}

	String sessionsKey(UUID userId) {
		return keyspace.key("auth:" + config.generation() + ":{u:" + userId + "}:sessions");
	}

	private List<String> sessionKeys(RefreshToken token) {
		return List.of(sessionKey(token.userId(), token.sessionId()), sessionsKey(token.userId()));
	}

	private <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
		try {
			return redis.execute(script, keys, args);
		} catch (DataAccessException e) {
			log.warn("로그인 세션 저장소(Redis) 호출에 실패했습니다. cause={}", e.getClass().getSimpleName());
			throw new BusinessException(CommonErrorCode.TEMPORARILY_UNAVAILABLE);
		}
	}

	@SuppressWarnings("unchecked")
	private static List<String> strings(List<?> raw) {
		return raw == null ? List.of() : (List<String>)raw;
	}

	/**
	 * @param refreshToken      쿠키로 내려줄 refresh 토큰
	 * @param absoluteExpiresAt 세션 절대 만료(쿠키 Max-Age 계산용)
	 */
	public record IssuedSession(RefreshToken refreshToken, Instant absoluteExpiresAt) {
	}

	public enum RotationOutcome {
		ROTATED,
		// 유예 안의 직전 refresh: 바꾸지 않고 이미 발급한 같은 토큰을 다시 줌
		REISSUED,
		// 세션 없음·위치 불일치(아무것도 지우지 않음)
		NOT_FOUND,
		// 절대 수명 경과(세션 폐기)
		EXPIRED,
		// 이미 회전된 과거 refresh(유예 지남·두 단계 이전, 세션 폐기)
		REUSED
	}

	/**
	 * @param refreshToken      ROTATED·REISSUED일 때 내려줄 refresh 토큰
	 * @param absoluteExpiresAt ROTATED·REISSUED일 때 세션 절대 만료(연장 없음)
	 */
	public record Rotation(RotationOutcome outcome, RefreshToken refreshToken, Instant absoluteExpiresAt) {

		public boolean rotated() {
			return outcome == RotationOutcome.ROTATED || outcome == RotationOutcome.REISSUED;
		}
	}
}
