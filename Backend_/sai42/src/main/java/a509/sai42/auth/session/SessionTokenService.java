package a509.sai42.auth.session;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.auth.AuthProperties;
import a509.sai42.auth.session.LoginSessionStore.IssuedSession;
import a509.sai42.auth.session.LoginSessionStore.Rotation;
import a509.sai42.auth.session.LoginSessionStore.RotationOutcome;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.security.JwtTokenProvider;
import a509.sai42.common.security.JwtTokenProvider.AccessToken;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 로그인 세션과 토큰 발급·회전·폐기(ERD 11.5.4, API 6.21). 로그인·가입 자동 로그인·토큰 재발급·로그아웃이 함께 쓴다.
 * access 요청은 Redis를 보지 않고, 이 서비스는 로그인·refresh·로그아웃에서만 Redis 세션을 쓴다.
 */
@Service
public class SessionTokenService {

	private static final Logger log = LoggerFactory.getLogger(SessionTokenService.class);

	private final LoginSessionStore sessions;
	private final JwtTokenProvider jwtTokenProvider;
	private final UserRepository users;
	private final String generation;

	public SessionTokenService(LoginSessionStore sessions, JwtTokenProvider jwtTokenProvider, UserRepository users,
		AuthProperties properties) {
		this.sessions = sessions;
		this.jwtTokenProvider = jwtTokenProvider;
		this.users = users;
		this.generation = properties.session().generation();
	}

	/**
	 * 새 세션을 만들고 토큰을 발급한다. 계정 확인(비밀번호·ACTIVE)은 호출자가 먼저 한다.
	 * Redis 저장에 실패하면 503이며 토큰을 발급하지 않는다.
	 */
	public SessionTokens issue(UUID userId) {
		IssuedSession session = sessions.create(userId);
		RefreshToken refresh = session.refreshToken();
		return new SessionTokens(userId, jwtTokenProvider.issueAccessToken(userId, refresh.sessionId(), generation),
			refresh, session.absoluteExpiresAt());
	}

	/**
	 * refresh 회전. 무효·만료·재사용·형식 오류와 비활성 계정은 모두 401 REFRESH_TOKEN_INVALID(응답은 원인 구분 없음).
	 * 로그아웃 원인 확인용으로 거절 이유만 서버 로그에 남긴다(토큰 원문·난수·digest는 남기지 않는다).
	 */
	public SessionTokens refresh(String refreshCookie) {
		if (refreshCookie == null) {
			throw rejected("COOKIE_MISSING", null);
		}
		RefreshToken presented = RefreshToken.parse(refreshCookie)
			.orElseThrow(() -> rejected("COOKIE_MALFORMED", null));
		Rotation rotation = sessions.rotate(presented);
		if (!rotation.rotated()) {
			throw rejected(rotation.outcome() == RotationOutcome.NOT_FOUND ? "SESSION_NOT_FOUND"
				: rotation.outcome().name(), presented);
		}
		UUID userId = presented.userId();
		Optional<User> user = users.findById(userId);
		if (user.isEmpty() || !user.get().isActive()) {
			// 탈퇴·정지는 RDB가 최종 근거다. 남은 세션은 이번에 정리한다.
			sessions.revokeSession(userId, presented.sessionId());
			throw rejected("ACCOUNT_INACTIVE", presented);
		}
		RefreshToken next = rotation.refreshToken();
		return new SessionTokens(userId, jwtTokenProvider.issueAccessToken(userId, next.sessionId(), generation),
			next, rotation.absoluteExpiresAt());
	}

	/**
	 * 로그아웃. 쿠키가 없거나 형식이 틀리거나 세션이 이미 없어도 성공이다. Redis 장애는 503(폐기 완료라 하지 않음).
	 */
	public void logout(String refreshCookie) {
		RefreshToken.parse(refreshCookie).ifPresent(sessions::revoke);
	}

	/**
	 * 로그인 전에 같은 브라우저의 이전 세션을 지운다(계정 확인이 끝난 뒤, 새 세션을 만들기 전에 호출).
	 * 이전 세션이 버려진 채 남아 계정당 세션 한도를 채우고 다른 기기의 세션을 밀어내지 않게 한다.
	 * 현재(또는 유예 안의 직전) 토큰일 때만 지우고, 다른 계정의 쿠키여도 지운다(새 쿠키로 덮어써져 어차피 버려진다).
	 * 쿠키가 없거나 형식이 틀리거나 세션이 이미 없으면 아무것도 하지 않는다. Redis 오류는 로그만 남기고 로그인을 막지 않는다.
	 *
	 * @param userId 지금 로그인하는 계정
	 */
	public void revokePrevious(UUID userId, String refreshCookie) {
		Optional<RefreshToken> previous = RefreshToken.parse(refreshCookie);
		if (previous.isEmpty()) {
			return;
		}
		try {
			if (sessions.revoke(previous.get())) {
				log.info("로그인 전 같은 브라우저의 이전 세션 정리 userId={} previousUserId={} sid={}", userId,
					previous.get().userId(), RefreshToken.shortSessionId(previous.get().sessionId()));
			}
		} catch (BusinessException e) {
			log.warn("로그인 전 이전 세션 정리 실패(로그인은 계속) userId={} code={}", userId, e.getErrorCode().code());
		}
	}

	private static BusinessException rejected(String reason, RefreshToken presented) {
		String session = presented == null ? ""
			: " userId=" + presented.userId() + " sid=" + RefreshToken.shortSessionId(presented.sessionId());
		log.info("refresh 거절 reason={}{}", reason, session);
		return new BusinessException(AuthErrorCode.REFRESH_TOKEN_INVALID);
	}

	/**
	 * @param refreshToken          refresh 쿠키 값
	 * @param sessionExpiresAt      세션 절대 만료(쿠키 Max-Age)
	 */
	public record SessionTokens(UUID userId, AccessToken accessToken, RefreshToken refreshToken,
								Instant sessionExpiresAt) {
	}
}
