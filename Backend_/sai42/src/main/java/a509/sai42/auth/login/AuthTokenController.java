package a509.sai42.auth.login;

import java.time.Instant;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.auth.AuthRateLimits;
import a509.sai42.auth.MembershipView;
import a509.sai42.auth.login.LoginService.LoginResult;
import a509.sai42.auth.session.RefreshCookies;
import a509.sai42.auth.session.SessionTokenService;
import a509.sai42.auth.session.SessionTokenService.SessionTokens;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.response.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 로그인·토큰 재발급·로그아웃(API 명세 6.21). 로그인 없이 호출하며(SecurityConfig 공개 경로) refresh는 쿠키로만 받는다.
 */
@RestController
@RequestMapping("/api/v1/auth")
class AuthTokenController {

	private final LoginService loginService;
	private final SessionTokenService sessionTokens;
	private final RefreshCookies refreshCookies;
	private final AuthRateLimits rateLimits;

	AuthTokenController(LoginService loginService, SessionTokenService sessionTokens, RefreshCookies refreshCookies,
		AuthRateLimits rateLimits) {
		this.loginService = loginService;
		this.sessionTokens = sessionTokens;
		this.refreshCookies = refreshCookies;
		this.rateLimits = rateLimits;
	}

	@PostMapping("/login")
	ApiResponse<LoginResponse> login(@Valid @RequestBody LoginRequest request,
		@CookieValue(name = RefreshCookies.NAME, required = false) String refreshCookie, HttpServletRequest httpRequest,
		HttpServletResponse response) {
		// 계정 존재 여부와 관계없이 시도마다 센다(계정 15분 10회, IP 15분 100회)
		rateLimits.checkLogin(request.email(), httpRequest.getRemoteAddr());
		// 이 브라우저의 이전 세션은 계정 확인 뒤 새 세션을 만들기 전에 지운다
		LoginResult result = loginService.login(request.email(), request.password(), refreshCookie);
		SessionTokens tokens = result.tokens();
		refreshCookies.write(response, tokens.refreshToken(), tokens.sessionExpiresAt());
		return ApiResponse.ok(new LoginResponse(tokens.accessToken().value(), tokens.accessToken().expiresAt(),
			new LoginUser(result.userId(), result.companyId(), result.membership())));
	}

	@PostMapping("/token/refresh")
	ApiResponse<TokenResponse> refresh(
		@CookieValue(name = RefreshCookies.NAME, required = false) String refreshCookie,
		HttpServletResponse response) {
		SessionTokens tokens;
		try {
			tokens = sessionTokens.refresh(refreshCookie);
		} catch (BusinessException e) {
			if (e.getErrorCode() == AuthErrorCode.REFRESH_TOKEN_INVALID) {
				// 다시 쓸 수 없는 쿠키는 지운다(오류 응답에도 Set-Cookie가 남는다)
				refreshCookies.clear(response);
			}
			throw e;
		}
		refreshCookies.write(response, tokens.refreshToken(), tokens.sessionExpiresAt());
		return ApiResponse.ok(new TokenResponse(tokens.accessToken().value(), tokens.accessToken().expiresAt()));
	}

	/**
	 * 발급된 access JWT는 만료(최대 15분)까지 유효하다. FE는 메모리의 access 토큰을 바로 버린다.
	 */
	@PostMapping("/logout")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void logout(@CookieValue(name = RefreshCookies.NAME, required = false) String refreshCookie,
		HttpServletResponse response) {
		// Redis 장애면 여기서 503이 나가고 쿠키는 지우지 않는다(서버 폐기 전에는 완료라 하지 않음)
		sessionTokens.logout(refreshCookie);
		refreshCookies.clear(response);
	}

	/**
	 * @param password 72바이트(BCrypt 한계)를 넘지 않게 제한한다. 가입 정책은 16자 이하
	 */
	record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 64) String password) {
	}

	record LoginResponse(String accessToken, Instant accessTokenExpiresAt, LoginUser user) {
	}

	/**
	 * 6.2 membership 필드(serviceRole·companyRole·connectionStatus·displayStatus·domainVerified)를 펼쳐 담는다.
	 *
	 * @param companyId 활성 기업 연결이 없으면 null(connectionStatus UNLINKED)
	 */
	record LoginUser(UUID userId, UUID companyId, @JsonUnwrapped MembershipView membership) {
	}

	record TokenResponse(String accessToken, Instant accessTokenExpiresAt) {
	}
}
