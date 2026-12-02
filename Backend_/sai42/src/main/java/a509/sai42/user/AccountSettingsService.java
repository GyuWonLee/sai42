package a509.sai42.user;

import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.auth.AuthRateLimits;
import a509.sai42.auth.session.LoginSessionStore;
import a509.sai42.auth.signup.PasswordPolicy;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;

/**
 * 계정 설정: 본인 이름·비밀번호 변경. 탈퇴와 같은 사용자 행 잠금으로 직렬화하고, 잠근 뒤 활성 계정인지 다시 본다.
 */
@Service
class AccountSettingsService {

	private static final Logger log = LoggerFactory.getLogger(AccountSettingsService.class);

	private final UserRepository users;
	private final PasswordEncoder passwordEncoder;
	private final AuthRateLimits rateLimits;
	private final LoginSessionStore sessions;
	private final TransactionTemplate transactionTemplate;

	AccountSettingsService(UserRepository users, PasswordEncoder passwordEncoder, AuthRateLimits rateLimits,
		LoginSessionStore sessions, TransactionTemplate transactionTemplate) {
		this.users = users;
		this.passwordEncoder = passwordEncoder;
		this.rateLimits = rateLimits;
		this.sessions = sessions;
		this.transactionTemplate = transactionTemplate;
	}

	/**
	 * @param name 앞뒤 공백을 지운 새 이름(50자 이하)
	 * @throws BusinessException 401 AUTHENTICATION_REQUIRED(탈퇴·비활성 계정)
	 */
	@Transactional
	public void rename(UUID userId, String name) {
		User user = activeUser(users.findByIdForUpdate(userId).orElse(null));
		if (!name.equals(user.getDisplayName())) {
			user.rename(name);
		}
	}

	/**
	 * 현재 비밀번호를 확인하고 새 비밀번호로 바꾼 뒤, 지금 쓰는 세션만 남기고 다른 로그인 세션을 끊는다.
	 * <ul>
	 *   <li>새 비밀번호 정책 위반·현재와 같은 비밀번호는 시도로 세기 전에 거른다(입력 실수로 막히지 않게)</li>
	 *   <li>현재 비밀번호 확인은 사용자당 15분 5회(탈퇴 재확인과 공용, 넘으면 429)</li>
	 *   <li>BCrypt 비교·인코딩은 느려서 잠금 전에 하고, 잠근 뒤 해시가 그 사이 바뀌지 않았는지 본다</li>
	 *   <li>세션 폐기는 커밋 뒤에 한다(Redis는 되돌릴 수 없어서). 실패하면 비밀번호는 바뀐 채 다른 기기 세션이 만료 때까지 남으므로
	 *       경고 로그를 남긴다. 회원은 비밀번호를 한 번 더 바꾸면 다시 폐기된다</li>
	 * </ul>
	 *
	 * @param keepSessionId 요청한 access 토큰의 세션 ID. 없으면 모든 세션을 끊는다
	 * @throws BusinessException 422 PASSWORD_POLICY_VIOLATION, 422 VALIDATION_ERROR(현재와 같음), 429 TOO_MANY_REQUESTS,
	 *                           422 PASSWORD_MISMATCH, 401 AUTHENTICATION_REQUIRED
	 */
	public void changePassword(UUID userId, String keepSessionId, String currentPassword, String newPassword) {
		PasswordPolicy.validate(newPassword);
		if (newPassword.equals(currentPassword)) {
			throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
				List.of(new FieldErrorDetail("newPassword", "현재 비밀번호와 다른 비밀번호를 입력해 주세요.")));
		}
		rateLimits.checkPasswordConfirm(userId);
		String checkedHash = activeUser(users.findById(userId).orElse(null)).getPasswordHash();
		if (!passwordEncoder.matches(currentPassword, checkedHash)) {
			throw new BusinessException(AuthErrorCode.PASSWORD_MISMATCH);
		}
		String newHash = passwordEncoder.encode(newPassword);
		transactionTemplate.executeWithoutResult(status -> {
			User user = activeUser(users.findByIdForUpdate(userId).orElse(null));
			// 확인한 뒤 잠그기 전에 다른 요청이 비밀번호를 바꿨으면 지금 비밀번호로 다시 확인받는다
			if (!checkedHash.equals(user.getPasswordHash())) {
				throw new BusinessException(AuthErrorCode.PASSWORD_MISMATCH);
			}
			user.changePassword(newHash);
		});
		try {
			sessions.revokeAllExcept(userId, keepSessionId);
		} catch (RuntimeException e) {
			log.warn("비밀번호 변경 뒤 다른 세션 폐기 실패 cause={}", e.getClass().getSimpleName());
		}
	}

	private static User activeUser(User user) {
		if (user == null || !user.isActive()) {
			throw new BusinessException(CommonErrorCode.AUTHENTICATION_REQUIRED);
		}
		return user;
	}
}
