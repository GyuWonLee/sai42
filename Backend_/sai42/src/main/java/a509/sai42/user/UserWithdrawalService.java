package a509.sai42.user;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.auth.AuthRateLimits;
import a509.sai42.auth.session.LoginSessionStore;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.membership.CompanyMemberRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.conversation.ConversationPurgeService;
import a509.sai42.notice.retention.NoticeUserDataCleanup;

/**
 * 회원 탈퇴(API 6.19). 계정 행은 작성자 기록이 가리켜 지우지 않고 WITHDRAWN으로 바꾸며, 개인정보 칸(이메일·이름·비밀번호·
 * 최근 로그인)은 바로 식별할 수 없는 값으로 덮어쓴다. 기업 자료는 기업 것이라 그대로 둔다.
 * <ul>
 *   <li>비밀번호가 틀리면 422 PASSWORD_MISMATCH. 확인 시도는 비밀번호 변경과 함께 사용자당 15분 5회(넘으면 429)</li>
 *   <li>기업 연결 정리는 MembershipCommandService.leaveForWithdrawal(관리자 탈퇴 차단, 요청 종료, 연결 종료)</li>
 *   <li>본인 AI 대화는 본문을 비우고 CLOSED(AI ConversationPurgeService), 공고 숨김·열람 기록 삭제(저장 공고·메모는 기업
 *       기록이라 유지)</li>
 *   <li>가입·소속 확인 요청의 자유 입력, 알림 설정·발송 기록은 바로 파기(WithdrawnUserDataRepository)</li>
 *   <li>커밋 뒤 로그인 세션을 모두 폐기한다. 폐기에 실패해도 매 요청 계정 상태 검사로 막힌다(3.1)</li>
 * </ul>
 * 분석 무효화는 하지 않는다. 탈퇴 트랜잭션에서는 기업 자료를 바꾸지 않기 때문이다. 마지막 연결 회원이 떠나면 정리 대기(ERD 156)만
 * 남기고, 회원 작성 기업 자료는 보관 기간 뒤 정리 작업이 지운다(그때 무효화).
 */
@Service
public class UserWithdrawalService {

	private static final Logger log = LoggerFactory.getLogger(UserWithdrawalService.class);

	private final UserRepository users;
	private final CompanyRepository companies;
	private final CompanyMemberRepository members;
	private final MembershipCommandService membershipCommands;
	private final ConversationPurgeService conversations;
	private final NoticeUserDataCleanup noticeUserData;
	private final WithdrawnUserDataRepository withdrawnUserData;
	private final LoginSessionStore sessions;
	private final PasswordEncoder passwordEncoder;
	private final AuthRateLimits rateLimits;
	private final TransactionTemplate transactionTemplate;
	private final Clock clock;

	public UserWithdrawalService(UserRepository users, CompanyRepository companies, CompanyMemberRepository members,
		MembershipCommandService membershipCommands, ConversationPurgeService conversations,
		NoticeUserDataCleanup noticeUserData, WithdrawnUserDataRepository withdrawnUserData, LoginSessionStore sessions,
		PasswordEncoder passwordEncoder, AuthRateLimits rateLimits,
		TransactionTemplate transactionTemplate, Clock clock) {
		this.users = users;
		this.companies = companies;
		this.members = members;
		this.membershipCommands = membershipCommands;
		this.conversations = conversations;
		this.noticeUserData = noticeUserData;
		this.withdrawnUserData = withdrawnUserData;
		this.sessions = sessions;
		this.passwordEncoder = passwordEncoder;
		this.rateLimits = rateLimits;
		this.transactionTemplate = transactionTemplate;
		this.clock = clock;
	}

	public void withdraw(UUID userId, String password) {
		// 현재 비밀번호 확인 시도 제한(비밀번호 변경과 공용, 사용자당 15분 5회)
		rateLimits.checkPasswordConfirm(userId);
		// 비밀번호 확인(BCrypt)은 느려서 잠금을 잡기 전에 한다
		User current = activeUser(users.findById(userId).orElse(null));
		if (!passwordEncoder.matches(password, current.getPasswordHash())) {
			throw new BusinessException(AuthErrorCode.PASSWORD_MISMATCH);
		}
		// 탈퇴 뒤 비밀번호 칸: 아무도 모르는 값의 해시(느린 인코딩도 잠금 전에)
		String unusablePasswordHash = passwordEncoder.encode(UUID.randomUUID().toString());
		transactionTemplate.executeWithoutResult(status -> {
			User user = activeUser(users.findByIdForUpdate(userId).orElse(null));
			Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
			members.findActiveCompanyId(userId).ifPresent(companyId -> {
				// 관리자 이전·가입 승인과 겹치지 않게 기업 행을 잠근 뒤 연결을 다시 읽는다
				companies.findByIdForUpdate(companyId).orElseThrow();
				membershipCommands.leaveForWithdrawal(userId, companyId, now);
			});
			conversations.purgeUserConversations(userId);
			noticeUserData.deleteForWithdrawnUser(userId);
			// 소속 종료로 바뀐 가입·소속 확인 요청을 먼저 반영해야 아래 비우기가 커밋 때 덮이지 않는다
			users.flush();
			withdrawnUserData.purge(userId);
			user.withdraw(now, unusablePasswordHash);
		});
		try {
			sessions.revokeAll(userId);
		} catch (RuntimeException e) {
			log.warn("탈퇴한 사용자의 세션 폐기 실패(계정 상태로 차단됨) cause={}", e.getClass().getSimpleName());
		}
	}

	private static User activeUser(User user) {
		if (user == null || !user.isActive()) {
			throw new BusinessException(CommonErrorCode.AUTHENTICATION_REQUIRED);
		}
		return user;
	}
}
