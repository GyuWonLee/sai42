package a509.sai42.auth.login;

import java.time.Clock;
import java.util.Optional;
import java.util.UUID;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.auth.EmailAddresses;
import a509.sai42.auth.MembershipView;
import a509.sai42.auth.session.SessionTokenService;
import a509.sai42.auth.session.SessionTokenService.SessionTokens;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 로그인(API 명세 6.21, ERD 11.5.4). 실패는 원인(계정 없음·비밀번호 불일치·정지)과 관계없이 401 LOGIN_FAILED이며,
 * 계정이 없어도 같은 비용의 BCrypt 비교를 해 응답 시간으로 계정 존재 여부가 드러나지 않게 한다.
 */
@Service
public class LoginService {

	private final UserRepository users;
	private final CompanyMemberRepository members;
	private final PasswordEncoder passwordEncoder;
	private final SessionTokenService sessionTokens;
	private final TransactionTemplate transactionTemplate;
	private final Clock clock;
	// 계정이 없을 때 비교할 해시(기동 시 한 번 만든다)
	private final String dummyPasswordHash;

	public LoginService(UserRepository users, CompanyMemberRepository members, PasswordEncoder passwordEncoder,
		SessionTokenService sessionTokens, TransactionTemplate transactionTemplate, Clock clock) {
		this.users = users;
		this.members = members;
		this.passwordEncoder = passwordEncoder;
		this.sessionTokens = sessionTokens;
		this.transactionTemplate = transactionTemplate;
		this.clock = clock;
		this.dummyPasswordHash = passwordEncoder.encode(UUID.randomUUID().toString());
	}

	/**
	 * @param previousRefreshCookie 이 브라우저가 보낸 기존 refresh 쿠키(없으면 null). 계정 확인 뒤 새 세션을 만들기 전에
	 *                              그 세션을 지운다(버려진 세션이 세션 한도를 채워 다른 기기를 밀어내지 않게)
	 */
	public LoginResult login(String email, String password, String previousRefreshCookie) {
		Optional<User> found = users.findNotWithdrawnByEmail(EmailAddresses.normalize(email));
		String hash = found.map(User::getPasswordHash).orElse(dummyPasswordHash);
		boolean matches = passwordEncoder.matches(password, hash);
		if (found.isEmpty() || !matches || !found.get().isActive()) {
			throw new BusinessException(AuthErrorCode.LOGIN_FAILED);
		}
		User user = found.get();
		sessionTokens.revokePrevious(user.getId(), previousRefreshCookie);
		// 세션 저장에 실패하면 토큰도 없고 최근 로그인 시각도 바꾸지 않는다
		SessionTokens tokens = sessionTokens.issue(user.getId());
		transactionTemplate.executeWithoutResult(status ->
			users.findById(user.getId()).ifPresent(managed -> managed.recordLogin(clock.instant())));
		Optional<CompanyMember> member = members.findByUserIdAndEndedAtIsNull(user.getId());
		MembershipView membership = member.map(active -> MembershipView.of(user.getServiceRole(), active))
			.orElse(MembershipView.unlinked(user.getServiceRole()));
		return new LoginResult(tokens, user.getId(), member.map(CompanyMember::getCompanyId).orElse(null),
			membership);
	}

	/**
	 * @param companyId 활성 기업 연결의 기업. 연결이 없으면 null
	 */
	public record LoginResult(SessionTokens tokens, UUID userId, UUID companyId, MembershipView membership) {
	}
}
