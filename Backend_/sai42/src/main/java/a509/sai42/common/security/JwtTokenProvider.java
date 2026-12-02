package a509.sai42.common.security;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.security.oauth2.jose.jws.JwsAlgorithms;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Component;

/**
 * Access JWT 발급(ERD 11.5.1 최소 claim: sub, sid, iss, aud, iat, exp, jti, authGeneration).
 * 권한은 매 요청 RDB에서 읽으므로(API 명세 3.1) 기업 역할·소속은 넣지 않는다. 일반 요청은 Redis 세션을 조회하지 않으며,
 * sid·authGeneration은 로그 추적과 세션 정리용이다.
 */
@Component
public class JwtTokenProvider {

	public static final String CLAIM_SESSION_ID = "sid";
	public static final String CLAIM_AUTH_GENERATION = "authGeneration";

	private final JwtEncoder jwtEncoder;
	private final JwtProperties properties;
	private final Clock clock;

	public JwtTokenProvider(JwtEncoder jwtEncoder, JwtProperties properties, Clock clock) {
		this.jwtEncoder = jwtEncoder;
		this.properties = properties;
		this.clock = clock;
	}

	/**
	 * @param sessionId      로그인 세션 ID(Redis 세션 sid)
	 * @param authGeneration 세션 세대(AUTH_SESSION_GENERATION)
	 */
	public AccessToken issueAccessToken(UUID userId, String sessionId, String authGeneration) {
		Instant issuedAt = Instant.now(clock);
		Instant expiresAt = issuedAt.plus(properties.accessTokenTtl());
		JwtClaimsSet claims = JwtClaimsSet.builder()
			.issuer(JwtProperties.ISSUER)
			.audience(List.of(JwtProperties.AUDIENCE))
			.subject(userId.toString())
			.issuedAt(issuedAt)
			.expiresAt(expiresAt)
			.id(UUID.randomUUID().toString())
			.claim(CLAIM_SESSION_ID, sessionId)
			.claim(CLAIM_AUTH_GENERATION, authGeneration)
			.build();
		JwsHeader header = JwsHeader.with(MacAlgorithm.from(JwsAlgorithms.HS256)).build();
		String token = jwtEncoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
		return new AccessToken(token, expiresAt);
	}

	public record AccessToken(String value, Instant expiresAt) {
	}
}
