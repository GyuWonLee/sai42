package a509.sai42.common.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/**
 * exp·nbf 검증. 만료를 다른 검증 실패와 구분해 401 TOKEN_EXPIRED로 응답하기 위한 검증기.
 * 기본 JwtTimestampValidator는 만료와 서명 오류가 같은 오류 코드라 FE가 refresh 여부를 판단할 수 없다.
 */
class AccessTokenExpiryValidator implements OAuth2TokenValidator<Jwt> {

	static final String TOKEN_EXPIRED_ERROR = "token_expired";

	private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);

	private final Clock clock;

	AccessTokenExpiryValidator() {
		this(Clock.systemUTC());
	}

	AccessTokenExpiryValidator(Clock clock) {
		this.clock = clock;
	}

	@Override
	public OAuth2TokenValidatorResult validate(Jwt jwt) {
		Instant expiresAt = jwt.getExpiresAt();
		if (expiresAt == null) {
			return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "exp 클레임이 없습니다.", null));
		}
		Instant now = Instant.now(clock);
		if (now.minus(CLOCK_SKEW).isAfter(expiresAt)) {
			return OAuth2TokenValidatorResult.failure(new OAuth2Error(TOKEN_EXPIRED_ERROR, "access 토큰이 만료되었습니다.", null));
		}
		// 기본 JwtTimestampValidator를 대체하므로 nbf(이 시각 전에는 무효)도 여기서 검사한다.
		Instant notBefore = jwt.getNotBefore();
		if (notBefore != null && now.plus(CLOCK_SKEW).isBefore(notBefore)) {
			return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "아직 사용할 수 없는 토큰입니다.", null));
		}
		return OAuth2TokenValidatorResult.success();
	}
}
