package a509.sai42.user;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.security.CurrentUser;
import a509.sai42.common.security.JwtTokenProvider;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 계정 설정: 본인 비밀번호 변경. 현재 비밀번호를 확인한 뒤 바꾸고, 이 요청의 로그인 세션만 남기고 다른 세션을 끊는다.
 */
@RestController
class PasswordChangeController {

	private final AccountSettingsService accountSettings;

	PasswordChangeController(AccountSettingsService accountSettings) {
		this.accountSettings = accountSettings;
	}

	@PutMapping("/api/v1/users/me/password")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void change(@CurrentUser UUID userId, @Valid @RequestBody PasswordChangeRequest request,
		Authentication authentication) {
		accountSettings.changePassword(userId, sessionId(authentication), request.currentPassword(),
			request.newPassword());
	}

	// 지금 세션은 access 토큰의 sid로 구분한다(refresh 쿠키는 /api/v1/auth 경로에만 온다)
	private static String sessionId(Authentication authentication) {
		return authentication instanceof JwtAuthenticationToken jwt
			? jwt.getToken().getClaimAsString(JwtTokenProvider.CLAIM_SESSION_ID)
			: null;
	}

	/**
	 * 길이는 로그인과 같게 제한한다(72바이트 BCrypt 한계 안). 새 비밀번호 정책은 서비스에서 검사한다.
	 */
	record PasswordChangeRequest(@NotNull @Size(max = 64) String currentPassword,
								 @NotNull @Size(max = 64) String newPassword) {
	}
}
