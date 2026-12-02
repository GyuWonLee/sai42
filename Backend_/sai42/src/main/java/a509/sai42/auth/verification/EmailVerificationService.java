package a509.sai42.auth.verification;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.auth.AuthProperties;
import a509.sai42.auth.EmailAddresses;
import a509.sai42.auth.verification.EmailVerificationChallenge.State;
import a509.sai42.auth.verification.VerificationCodeSender.VerificationMailException;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.exception.RateLimitExceededException;
import a509.sai42.user.UserRepository;

/**
 * 가입 이메일 인증(API 명세 6.1)과 비밀번호 재설정 코드(6.19B). 두 용도는 같은 표·상태 전이를 쓰고 용도(purpose)로만 나뉜다. challenge 행을 잠그고 상태를 바꾸므로 동시 요청은 한 건씩 처리된다.
 * <ul>
 *   <li>발급·재발송: 트랜잭션 커밋 후 메일을 보내고, 실패하면 그 코드만 무효화한다(ERD 11.4.2-3)</li>
 *   <li>확인: 틀린 코드의 실패 횟수·잠금을 커밋한 뒤 오류를 던진다(롤백으로 실패 횟수가 사라지지 않게)</li>
 *   <li>가입 소비: 가입 트랜잭션 안에서 잠그고 consumed_at을 남겨 계정 생성과 함께 커밋·롤백된다</li>
 * </ul>
 * challenge가 없거나 이메일이 다르면 진행 중인 인증을 드러내지 않도록 EXPIRED로 응답한다.
 */
@Service
public class EmailVerificationService {

	private static final Logger log = LoggerFactory.getLogger(EmailVerificationService.class);

	private final EmailVerificationChallengeRepository challenges;
	private final EmailVerificationCrypto crypto;
	private final VerificationCodeSender sender;
	private final VerificationMailDispatcher dispatcher;
	private final UserRepository users;
	private final AuthProperties.EmailVerification config;
	private final TransactionTemplate transactionTemplate;
	private final Clock clock;

	EmailVerificationService(EmailVerificationChallengeRepository challenges, EmailVerificationCrypto crypto,
		VerificationCodeSender sender, VerificationMailDispatcher dispatcher, UserRepository users,
		AuthProperties properties, TransactionTemplate transactionTemplate, Clock clock) {
		this.challenges = challenges;
		this.crypto = crypto;
		this.sender = sender;
		this.dispatcher = dispatcher;
		this.users = users;
		this.config = properties.emailVerification();
		this.transactionTemplate = transactionTemplate;
		this.clock = clock;
	}

	/**
	 * 코드 발급. 진행 중인 인증(ISSUED·LOCKED·만료된 VERIFIED)은 새 challenge로 바꾼다.
	 * 가입 여부가 드러나지 않게 이미 가입된 이메일(탈퇴 제외)도 같은 응답을 주고, 코드 대신 이미 가입 안내 메일을 보낸다.
	 * 두 경우 모두 요청 안에서 메일 한 통을 보내므로 응답 시간·메일 실패(502)로도 구분되지 않는다.
	 */
	public IssuedCode issue(String email) {
		return issue(ChallengePurpose.SIGNUP, email, signupDelivery(email));
	}

	/**
	 * 비밀번호 재설정 코드 발급. 가입 여부가 드러나지 않게 보낼 계정이 없어도 challenge를 만들고 같은 응답을 준다.
	 *
	 * @param deliverable 활성 계정이 있어 메일을 보낼지. false면 코드는 아무에게도 가지 않는다
	 */
	IssuedCode issuePasswordReset(String email, boolean deliverable) {
		return issue(ChallengePurpose.PASSWORD_RESET, email, deliverable ? Delivery.CODE : Delivery.NONE);
	}

	private IssuedCode issue(ChallengePurpose purpose, String email, Delivery delivery) {
		String normalized = EmailAddresses.normalize(email);
		String emailFp = crypto.emailFingerprint(normalized);
		PendingCode pending;
		try {
			pending = transactionTemplate.execute(status -> issueLocked(purpose, emailFp));
		} catch (DataIntegrityViolationException e) {
			// 같은 이메일의 최초 발급이 동시에 들어와 다른 요청이 먼저 만들었다(uqx_email_challenges_pending).
			throw new RateLimitExceededException(config.resendCooldown());
		}
		return deliver(purpose, normalized, pending, delivery);
	}

	/**
	 * 재발송. 이전 코드는 무효가 되고 실패 횟수·절대 수명은 그대로다. 이미 가입된 이메일이면 발급과 같이 안내 메일을 다시 보낸다.
	 */
	public IssuedCode resend(UUID challengeId, String email) {
		return resend(ChallengePurpose.SIGNUP, challengeId, email, signupDelivery(email));
	}

	/**
	 * 비밀번호 재설정 코드 재발송. deliverable은 발급과 같다.
	 */
	IssuedCode resendPasswordReset(UUID challengeId, String email, boolean deliverable) {
		return resend(ChallengePurpose.PASSWORD_RESET, challengeId, email, deliverable ? Delivery.CODE : Delivery.NONE);
	}

	private IssuedCode resend(ChallengePurpose purpose, UUID challengeId, String email, Delivery delivery) {
		String normalized = EmailAddresses.normalize(email);
		String emailFp = crypto.emailFingerprint(normalized);
		PendingCode pending = transactionTemplate.execute(status -> {
			Instant now = now();
			EmailVerificationChallenge challenge = findOwned(challengeId, emailFp, purpose, now);
			if (challenge.getState() == State.LOCKED) {
				throw new BusinessException(AuthErrorCode.EMAIL_VERIFICATION_LOCKED);
			}
			if (challenge.getState() == State.VERIFIED) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
			}
			requireCooldownPassed(challenge, now);
			challenge.reissueCode(now, config.codeTtl(), config.resendCooldown());
			return assignNewCode(challenge);
		});
		return deliver(purpose, normalized, pending, delivery);
	}

	// 가입 인증: 이미 가입된 이메일(탈퇴 제외)이면 코드 대신 안내 메일
	private Delivery signupDelivery(String email) {
		return users.existsNotWithdrawnByEmail(EmailAddresses.normalize(email)) ? Delivery.ALREADY_REGISTERED
			: Delivery.CODE;
	}

	/**
	 * 코드 확인. 맞으면 가입에 쓸 proof를 발급한다(원문은 이 응답에서만 한 번 전달).
	 */
	public VerifiedProof confirm(UUID challengeId, String email, String code) {
		String emailFp = crypto.emailFingerprint(EmailAddresses.normalize(email));
		ConfirmOutcome outcome = transactionTemplate.execute(status -> {
			Instant now = now();
			EmailVerificationChallenge challenge = findOwned(challengeId, emailFp, ChallengePurpose.SIGNUP, now);
			if (challenge.getState() == State.LOCKED) {
				throw new BusinessException(AuthErrorCode.EMAIL_VERIFICATION_LOCKED);
			}
			if (challenge.getState() == State.VERIFIED) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
			}
			if (!challenge.isCodeUsable(now)) {
				throw new BusinessException(AuthErrorCode.EMAIL_VERIFICATION_EXPIRED);
			}
			String digest = crypto.codeDigest(challenge.getId(), emailFp, challenge.getCodeVersion(), code);
			if (!EmailVerificationCrypto.matches(challenge.getCodeDigest(), digest)) {
				boolean locked = challenge.recordFailure(config.maxFailures());
				return ConfirmOutcome.failed(locked);
			}
			String proof = crypto.newProof();
			challenge.markVerified(now, crypto.proofDigest(challenge.getId(), proof), config.proofTtl());
			return ConfirmOutcome.verified(new VerifiedProof(proof, challenge.getProofExpiresAt()));
		});
		// 실패 횟수·잠금은 위 트랜잭션에서 이미 커밋됐다.
		if (outcome.proof() == null) {
			throw new BusinessException(outcome.locked()
				? AuthErrorCode.EMAIL_VERIFICATION_LOCKED
				: AuthErrorCode.EMAIL_VERIFICATION_CODE_INVALID);
		}
		return outcome.proof();
	}

	/**
	 * 가입 전 proof 확인(잠그지 않음, 소비하지 않음). 외부 API를 부르기 전에 잘못된 proof를 빠르게 거절하는 용도이며
	 * 가입(6.2)과 사업자 확인(6.3)이 쓴다. 실제 소비는 가입 트랜잭션의 consumeForSignup이 다시 확인한다.
	 */
	@Transactional(readOnly = true)
	public void checkProof(UUID challengeId, String email, String proof) {
		String emailFp = crypto.emailFingerprint(EmailAddresses.normalize(email));
		EmailVerificationChallenge challenge = challenges.findById(challengeId)
			.filter(found -> found.belongsTo(emailFp, ChallengePurpose.SIGNUP))
			.orElseThrow(() -> new BusinessException(AuthErrorCode.EMAIL_VERIFICATION_REQUIRED));
		requireUsableProof(challenge, proof, now());
	}

	/**
	 * 가입 트랜잭션 안에서 proof를 소비한다. 가입이 롤백되면 소비도 롤백되어 다시 쓸 수 있다.
	 *
	 * @return 이메일 소유 확인 시각(users.email_verified_at)
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public Instant consumeForSignup(UUID challengeId, String email, String proof) {
		String emailFp = crypto.emailFingerprint(EmailAddresses.normalize(email));
		EmailVerificationChallenge challenge = challenges.findByIdForUpdate(challengeId)
			.filter(found -> found.belongsTo(emailFp, ChallengePurpose.SIGNUP))
			.orElseThrow(() -> new BusinessException(AuthErrorCode.EMAIL_VERIFICATION_REQUIRED));
		Instant now = now();
		requireUsableProof(challenge, proof, now);
		challenge.consume(now);
		return challenge.getVerifiedAt();
	}

	/**
	 * 비밀번호 재설정 코드 확인과 소비(호출자 트랜잭션 안). 맞으면 확인 완료로 바꾸고 바로 소비해 다시 쓸 수 없다.
	 * 틀린 코드는 예외 없이 결과로 돌려준다: 호출자가 커밋한 뒤 오류를 던져야 실패 횟수·잠금이 남는다.
	 *
	 * @throws BusinessException 만료·없음·다른 이메일·다른 용도(EXPIRED), 이미 잠김(LOCKED)
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	ResetCodeCheck consumePasswordResetCode(UUID challengeId, String email, String code) {
		String emailFp = crypto.emailFingerprint(EmailAddresses.normalize(email));
		Instant now = now();
		EmailVerificationChallenge challenge = findOwned(challengeId, emailFp, ChallengePurpose.PASSWORD_RESET, now);
		if (challenge.getState() == State.LOCKED) {
			throw new BusinessException(AuthErrorCode.EMAIL_VERIFICATION_LOCKED);
		}
		if (!challenge.isCodeUsable(now)) {
			throw new BusinessException(AuthErrorCode.EMAIL_VERIFICATION_EXPIRED);
		}
		String digest = crypto.codeDigest(challenge.getId(), emailFp, challenge.getCodeVersion(), code);
		if (!EmailVerificationCrypto.matches(challenge.getCodeDigest(), digest)) {
			return challenge.recordFailure(config.maxFailures()) ? ResetCodeCheck.LOCKED : ResetCodeCheck.MISMATCH;
		}
		// 표 제약상 확인 완료(VERIFIED)는 proof 값이 필요하다. 재설정은 proof를 내주지 않으므로 버리는 값을 둔다
		challenge.markVerified(now, crypto.proofDigest(challenge.getId(), crypto.newProof()), config.proofTtl());
		challenge.consume(now);
		return ResetCodeCheck.MATCHED;
	}

	/**
	 * 절대 수명이 지난 challenge 정리.
	 */
	@Transactional
	public int purgeExpired(int batchSize) {
		return challenges.deleteExpired(now(), batchSize);
	}

	private PendingCode issueLocked(ChallengePurpose purpose, String emailFp) {
		Instant now = now();
		challenges.findActiveForUpdate(emailFp, purpose.code()).ifPresent(existing -> {
			if (!existing.isExpired(now)) {
				if (existing.isUsableVerified(now)) {
					throw new BusinessException(CommonErrorCode.STATE_CONFLICT);
				}
				requireCooldownPassed(existing, now);
			}
			challenges.delete(existing);
			challenges.flush();
		});
		EmailVerificationChallenge challenge = EmailVerificationChallenge.issue(emailFp, purpose, now,
			config.codeTtl(), config.resendCooldown(), config.challengeTtl());
		PendingCode pending = assignNewCode(challenge);
		challenges.saveAndFlush(challenge);
		return pending;
	}

	private PendingCode assignNewCode(EmailVerificationChallenge challenge) {
		String code = crypto.newCode();
		challenge.assignCode(crypto.codeDigest(challenge.getId(), challenge.getEmailFp(), challenge.getCodeVersion(),
			code));
		return new PendingCode(challenge.getId(), challenge.getCodeVersion(), code, challenge.getCodeExpiresAt(),
			challenge.getResendAvailableAt());
	}

	private IssuedCode deliver(ChallengePurpose purpose, String normalizedEmail, PendingCode pending, Delivery delivery) {
		if (purpose == ChallengePurpose.PASSWORD_RESET) {
			// 비밀번호 재설정은 활성 계정에만 메일을 보내므로 요청 밖에서 보낸다. 실패해도 응답은 같고 코드만 무효화한다
			if (delivery == Delivery.CODE) {
				dispatcher.dispatch(purpose, pending.challengeId(),
					() -> sender.send(purpose, normalizedEmail, pending.code(), pending.codeExpiresAt()),
					() -> invalidate(pending));
			}
			return issued(pending, delivery);
		}
		try {
			switch (delivery) {
				case CODE -> sender.send(purpose, normalizedEmail, pending.code(), pending.codeExpiresAt());
				case ALREADY_REGISTERED -> sender.sendAlreadyRegistered(normalizedEmail);
				// 보낼 계정이 없다(비밀번호 재설정). 응답 모양은 같고 코드는 아무에게도 가지 않는다
				case NONE -> {
				}
			}
		} catch (VerificationMailException e) {
			// 인증 코드·이메일은 로그에 남기지 않는다.
			log.warn("인증 메일 발송 실패 purpose={} challengeId={} cause={}", purpose, pending.challengeId(),
				e.getCause() == null ? "NOT_CONFIGURED" : e.getCause().getClass().getSimpleName());
			invalidate(pending);
			throw new BusinessException(CommonErrorCode.EXTERNAL_API_UNAVAILABLE);
		}
		return issued(pending, delivery);
	}

	// devCode는 local·test에서만 실린다(dev·prod에서 켜면 기동 실패). 코드 메일일 때만 있으므로 그 환경에서는 devCode 유무로
	// 가입 여부가 보인다. 운영 응답에는 devCode가 없어 영향 없음
	private IssuedCode issued(PendingCode pending, Delivery delivery) {
		return new IssuedCode(pending.challengeId(), pending.codeExpiresAt(), pending.resendAvailableAt(),
			delivery == Delivery.CODE && sender.exposesCode() ? pending.code() : null);
	}

	// 메일을 보내지 못한 코드는 쓸 수 없게 한다(그 사이 재발송으로 코드가 바뀌었으면 새 코드는 그대로)
	private void invalidate(PendingCode pending) {
		transactionTemplate.executeWithoutResult(status -> challenges.findByIdForUpdate(pending.challengeId())
			.ifPresent(challenge -> challenge.invalidateCodeIfCurrent(pending.codeVersion(), now())));
	}

	private EmailVerificationChallenge findOwned(UUID challengeId, String emailFp, ChallengePurpose purpose, Instant now) {
		return challenges.findByIdForUpdate(challengeId)
			.filter(challenge -> challenge.belongsTo(emailFp, purpose))
			.filter(challenge -> challenge.getConsumedAt() == null)
			.filter(challenge -> !challenge.isExpired(now))
			.orElseThrow(() -> new BusinessException(AuthErrorCode.EMAIL_VERIFICATION_EXPIRED));
	}

	private void requireCooldownPassed(EmailVerificationChallenge challenge, Instant now) {
		if (now.isBefore(challenge.getResendAvailableAt())) {
			throw new RateLimitExceededException(Duration.between(now, challenge.getResendAvailableAt()));
		}
	}

	private void requireUsableProof(EmailVerificationChallenge challenge, String proof, Instant now) {
		if (challenge.getState() != State.VERIFIED || challenge.getConsumedAt() != null
			|| !EmailVerificationCrypto.matches(challenge.getProofDigest(), crypto.proofDigest(challenge.getId(), proof))) {
			throw new BusinessException(AuthErrorCode.EMAIL_VERIFICATION_REQUIRED);
		}
		if (!challenge.isUsableVerified(now)) {
			throw new BusinessException(AuthErrorCode.EMAIL_VERIFICATION_EXPIRED);
		}
	}

	// PostgreSQL timestamptz(마이크로초)와 비교·저장 값이 같도록 맞춘다.
	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}

	/** 발급·재발송 때 보낼 메일. 코드는 늘 만들어 저장하고, 코드 메일일 때만 받는 사람이 코드를 안다. */
	private enum Delivery {
		CODE,
		// 가입 인증인데 이미 가입된 이메일: 코드 대신 안내 메일
		ALREADY_REGISTERED,
		// 비밀번호 재설정인데 활성 계정이 없음: 메일 없음
		NONE
	}

	/** 재설정 코드 확인 결과. MISMATCH·LOCKED는 실패 횟수를 커밋한 뒤 호출자가 errorCode로 던진다. */
	enum ResetCodeCheck {
		MATCHED(null),
		MISMATCH(AuthErrorCode.EMAIL_VERIFICATION_CODE_INVALID),
		LOCKED(AuthErrorCode.EMAIL_VERIFICATION_LOCKED);

		private final AuthErrorCode errorCode;

		ResetCodeCheck(AuthErrorCode errorCode) {
			this.errorCode = errorCode;
		}

		AuthErrorCode errorCode() {
			return errorCode;
		}
	}

	/**
	 * @param devCode local·test에서만 채운다(실제 메일은 보내지 않음). 재설정에서 보낼 계정이 없으면 null
	 */
	public record IssuedCode(UUID challengeId, Instant codeExpiresAt, Instant resendAvailableAt, String devCode) {
	}

	public record VerifiedProof(String emailVerificationProof, Instant proofExpiresAt) {
	}

	private record PendingCode(UUID challengeId, long codeVersion, String code, Instant codeExpiresAt,
							   Instant resendAvailableAt) {
	}

	private record ConfirmOutcome(VerifiedProof proof, boolean locked) {

		static ConfirmOutcome verified(VerifiedProof proof) {
			return new ConfirmOutcome(proof, false);
		}

		static ConfirmOutcome failed(boolean locked) {
			return new ConfirmOutcome(null, locked);
		}
	}
}
