package a509.sai42.common.security;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

import a509.sai42.common.config.SecretValues;

/**
 * Access JWT 설정(API 명세 3.1: HS256, 15분).
 */
@ConfigurationProperties(prefix = "sai42.jwt")
public record JwtProperties(String secret, Duration accessTokenTtl) {

	static final String ISSUER = "sai42";
	// 이 API 서버용 토큰만 받는다(ERD 11.5.1 aud)
	static final String AUDIENCE = "sai42-api";

	public JwtProperties {
		SecretValues.require(secret, "JWT_SECRET");
		if (accessTokenTtl == null || accessTokenTtl.isNegative() || accessTokenTtl.isZero()) {
			throw new IllegalStateException("sai42.jwt.access-token-ttl은 0보다 커야 합니다.");
		}
	}
}
