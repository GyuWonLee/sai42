package a509.sai42.user;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.auth.session.RefreshCookies;
import a509.sai42.common.security.CurrentUser;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 회원 탈퇴(API 6.19). 본인 확인을 위해 비밀번호를 다시 받는다. 성공하면 refresh 쿠키도 지운다.
 */
@RestController
class UserWithdrawalController {

	private final UserWithdrawalService withdrawals;
	private final RefreshCookies refreshCookies;

	UserWithdrawalController(UserWithdrawalService withdrawals, RefreshCookies refreshCookies) {
		this.withdrawals = withdrawals;
		this.refreshCookies = refreshCookies;
	}

	@DeleteMapping("/api/v1/users/me")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	void withdraw(@CurrentUser UUID userId, @Valid @RequestBody WithdrawalRequest request,
		HttpServletResponse response) {
		withdrawals.withdraw(userId, request.password());
		refreshCookies.clear(response);
	}

	/**
	 * @param password 72바이트(BCrypt 한계)를 넘지 않게 로그인과 같은 길이로 제한한다
	 */
	record WithdrawalRequest(@NotBlank @Size(max = 64) String password) {
	}
}
