package a509.sai42.auth.verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.auth.AuthErrorCode;
import a509.sai42.auth.verification.EmailVerificationService.IssuedCode;
import a509.sai42.auth.verification.EmailVerificationService.VerifiedProof;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.exception.ErrorCode;
import a509.sai42.common.exception.RateLimitExceededException;
import a509.sai42.support.IntegrationTest;
import a509.sai42.support.MutableClock;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 가입 이메일 인증 규칙(API 명세 6.1). test 프로필은 expose-dev-code=true라 발급 결과의 devCode로 코드를 받는다.
 */
@IntegrationTest
@Import(MutableClock.Config.class)
class EmailVerificationServiceTest {

	@Autowired
	EmailVerificationService service;

	@Autowired
	MutableClock clock;

	@Autowired
	UserRepository users;

	@Autowired
	TransactionTemplate transactionTemplate;

	@Autowired
	JdbcTemplate jdbc;

	@BeforeEach
	void resetClock() {
		clock.reset();
	}

	// 발급·확인

	@Test
	void 발급한_코드로_확인하면_가입용_proof를_받는다() {
		String email = uniqueEmail();
		IssuedCode issued = service.issue(email.toUpperCase());

		assertThat(issued.devCode()).matches("^[0-9]{6}$");
		assertThat(issued.codeExpiresAt()).isEqualTo(clock.instant().plus(Duration.ofMinutes(5)));
		assertThat(issued.resendAvailableAt()).isEqualTo(clock.instant().plus(Duration.ofSeconds(60)));

		VerifiedProof proof = service.confirm(issued.challengeId(), email, issued.devCode());
		assertThat(proof.emailVerificationProof()).hasSizeGreaterThanOrEqualTo(43);
		assertThat(proof.proofExpiresAt()).isEqualTo(clock.instant().plus(Duration.ofMinutes(10)));
		assertThat(row(issued.challengeId()).get("state")).isEqualTo("VERIFIED");
	}

	@Test
	void 이메일_코드_proof_원문은_저장하지_않는다() {
		String email = uniqueEmail();
		IssuedCode issued = service.issue(email);
		VerifiedProof proof = service.confirm(issued.challengeId(), email, issued.devCode());

		String stored = row(issued.challengeId()).toString();
		assertThat(stored).doesNotContain(email).doesNotContain(proof.emailVerificationProof());
		assertThat(row(issued.challengeId()).get("code_digest")).isNull();
	}

	@Test
	void 이미_가입된_이메일도_같은_응답을_주고_코드는_누구에게도_알려주지_않는다() {
		String email = uniqueEmail();
		users.save(User.signUp(email, "홍길동", "{bcrypt}hash", clock.instant()));
		IssuedCode fresh = service.issue(uniqueEmail());

		IssuedCode issued = service.issue(email);

		// 가입 여부가 드러나지 않게 새 가입과 응답 모양·시각이 같다(test의 devCode만 코드가 간 경우에 있음)
		assertThat(issued.challengeId()).isNotNull();
		assertThat(issued.codeExpiresAt()).isEqualTo(fresh.codeExpiresAt());
		assertThat(issued.resendAvailableAt()).isEqualTo(fresh.resendAvailableAt());
		assertThat(issued.devCode()).isNull();
		assertError(() -> service.confirm(issued.challengeId(), email, "000000"),
			AuthErrorCode.EMAIL_VERIFICATION_CODE_INVALID);

		clock.advance(Duration.ofSeconds(60));
		assertThat(service.resend(issued.challengeId(), email).devCode()).isNull();
	}

	@Test
	void 유효한_확인_완료가_있으면_새_코드를_발급하지_않고_proof가_만료되면_발급한다() {
		String email = uniqueEmail();
		IssuedCode issued = service.issue(email);
		service.confirm(issued.challengeId(), email, issued.devCode());

		clock.advance(Duration.ofMinutes(2));
		assertError(() -> service.issue(email), CommonErrorCode.STATE_CONFLICT);

		clock.advance(Duration.ofMinutes(9));
		IssuedCode reissued = service.issue(email);
		assertThat(reissued.challengeId()).isNotEqualTo(issued.challengeId());
		assertThat(countRows(issued.challengeId())).isZero();
	}

	// 실패·잠금

	@Test
	void 틀린_코드는_실패_횟수를_남기고_5번째에_잠긴다() {
		String email = uniqueEmail();
		IssuedCode issued = service.issue(email);
		String wrong = wrongCode(issued.devCode());

		for (int i = 1; i <= 4; i++) {
			assertError(() -> service.confirm(issued.challengeId(), email, wrong),
				AuthErrorCode.EMAIL_VERIFICATION_CODE_INVALID);
			assertThat(row(issued.challengeId()).get("failure_count")).isEqualTo(i);
		}
		assertError(() -> service.confirm(issued.challengeId(), email, wrong), AuthErrorCode.EMAIL_VERIFICATION_LOCKED);
		assertThat(row(issued.challengeId()).get("state")).isEqualTo("LOCKED");

		// 잠긴 뒤에는 맞는 코드도, 재발송도 거절하고 새 발급만 받는다(60초 뒤)
		assertError(() -> service.confirm(issued.challengeId(), email, issued.devCode()),
			AuthErrorCode.EMAIL_VERIFICATION_LOCKED);
		assertError(() -> service.resend(issued.challengeId(), email), AuthErrorCode.EMAIL_VERIFICATION_LOCKED);
		clock.advance(Duration.ofSeconds(60));
		IssuedCode fresh = service.issue(email);
		assertThat(service.confirm(fresh.challengeId(), email, fresh.devCode())).isNotNull();
	}

	// 재발송

	@Test
	void 재발송하면_이전_코드는_무효이고_실패_횟수는_유지된다() {
		String email = uniqueEmail();
		IssuedCode issued = service.issue(email);
		assertError(() -> service.confirm(issued.challengeId(), email, wrongCode(issued.devCode())),
			AuthErrorCode.EMAIL_VERIFICATION_CODE_INVALID);

		clock.advance(Duration.ofSeconds(60));
		IssuedCode resent = service.resend(issued.challengeId(), email);

		assertThat(resent.challengeId()).isEqualTo(issued.challengeId());
		if (!resent.devCode().equals(issued.devCode())) {
			assertError(() -> service.confirm(issued.challengeId(), email, issued.devCode()),
				AuthErrorCode.EMAIL_VERIFICATION_CODE_INVALID);
		}
		assertThat(row(issued.challengeId()).get("code_version")).isEqualTo(2L);
		assertThat((int) row(issued.challengeId()).get("failure_count")).isGreaterThanOrEqualTo(1);
		assertThat(service.confirm(issued.challengeId(), email, resent.devCode())).isNotNull();
	}

	@Test
	void 재발송과_재발급은_60초_안에_다시_할_수_없고_남은_시간을_알려준다() {
		String email = uniqueEmail();
		IssuedCode issued = service.issue(email);
		clock.advance(Duration.ofSeconds(20));

		assertThatThrownBy(() -> service.resend(issued.challengeId(), email))
			.isInstanceOfSatisfying(RateLimitExceededException.class,
				e -> assertThat(e.retryAfterSeconds()).isEqualTo(40));
		assertThatThrownBy(() -> service.issue(email)).isInstanceOf(RateLimitExceededException.class);
	}

	// 만료

	@Test
	void 코드는_5분_challenge는_30분이_지나면_만료된다() {
		String email = uniqueEmail();
		IssuedCode issued = service.issue(email);

		clock.advance(Duration.ofMinutes(5));
		assertError(() -> service.confirm(issued.challengeId(), email, issued.devCode()),
			AuthErrorCode.EMAIL_VERIFICATION_EXPIRED);

		IssuedCode resent = service.resend(issued.challengeId(), email);
		clock.advance(Duration.ofMinutes(25));
		assertError(() -> service.confirm(issued.challengeId(), email, resent.devCode()),
			AuthErrorCode.EMAIL_VERIFICATION_EXPIRED);
	}

	@Test
	void 다른_이메일이나_없는_challenge는_만료로_응답한다() {
		IssuedCode issued = service.issue(uniqueEmail());

		assertError(() -> service.confirm(issued.challengeId(), uniqueEmail(), issued.devCode()),
			AuthErrorCode.EMAIL_VERIFICATION_EXPIRED);
		assertError(() -> service.confirm(UUID.randomUUID(), uniqueEmail(), issued.devCode()),
			AuthErrorCode.EMAIL_VERIFICATION_EXPIRED);
	}

	// 동시성

	@Test
	void 맞는_코드로_동시에_확인해도_한_건만_성공한다() {
		String email = uniqueEmail();
		IssuedCode issued = service.issue(email);

		List<Object> results = runConcurrently(() -> service.confirm(issued.challengeId(), email, issued.devCode()));

		assertThat(results).filteredOn(VerifiedProof.class::isInstance).hasSize(1);
		assertThat(results).filteredOn(r -> r instanceof BusinessException e
			&& e.getErrorCode() == CommonErrorCode.STATE_CONFLICT).hasSize(1);
	}

	@Test
	void 같은_이메일로_동시에_처음_발급해도_challenge는_하나다() {
		String email = uniqueEmail();

		List<Object> results = runConcurrently(() -> service.issue(email));

		assertThat(results).filteredOn(IssuedCode.class::isInstance).hasSize(1);
		assertThat(results).filteredOn(RateLimitExceededException.class::isInstance).hasSize(1);
	}

	// 가입 소비

	@Test
	void proof는_가입_트랜잭션_안에서만_한_번_소비된다() {
		String email = uniqueEmail();
		IssuedCode issued = service.issue(email);
		VerifiedProof proof = service.confirm(issued.challengeId(), email, issued.devCode());

		assertThatThrownBy(() -> service.consumeForSignup(issued.challengeId(), email, proof.emailVerificationProof()))
			.isInstanceOf(IllegalTransactionStateException.class);

		// 가입이 롤백되면 소비도 롤백된다
		transactionTemplate.executeWithoutResult(status -> {
			service.consumeForSignup(issued.challengeId(), email, proof.emailVerificationProof());
			status.setRollbackOnly();
		});
		assertThat(row(issued.challengeId()).get("consumed_at")).isNull();

		Instant verifiedAt = transactionTemplate.execute(status ->
			service.consumeForSignup(issued.challengeId(), email, proof.emailVerificationProof()));
		assertThat(verifiedAt).isNotNull();
		assertThat(row(issued.challengeId()).get("consumed_at")).isNotNull();

		assertError(() -> transactionTemplate.execute(status ->
				service.consumeForSignup(issued.challengeId(), email, proof.emailVerificationProof())),
			AuthErrorCode.EMAIL_VERIFICATION_REQUIRED);
	}

	@Test
	void 위조_proof나_다른_이메일은_거절하고_10분이_지난_proof는_만료다() {
		String email = uniqueEmail();
		IssuedCode issued = service.issue(email);
		VerifiedProof proof = service.confirm(issued.challengeId(), email, issued.devCode());

		assertError(() -> service.checkProof(issued.challengeId(), email, "forged"),
			AuthErrorCode.EMAIL_VERIFICATION_REQUIRED);
		assertError(() -> service.checkProof(issued.challengeId(), uniqueEmail(), proof.emailVerificationProof()),
			AuthErrorCode.EMAIL_VERIFICATION_REQUIRED);
		service.checkProof(issued.challengeId(), email, proof.emailVerificationProof());

		clock.advance(Duration.ofMinutes(10));
		assertError(() -> service.checkProof(issued.challengeId(), email, proof.emailVerificationProof()),
			AuthErrorCode.EMAIL_VERIFICATION_EXPIRED);
	}

	// 정리

	@Test
	void 절대_수명이_지난_challenge를_정리한다() {
		IssuedCode issued = service.issue(uniqueEmail());

		clock.advance(Duration.ofMinutes(31));
		service.purgeExpired(1000);

		assertThat(countRows(issued.challengeId())).isZero();
	}

	private Map<String, Object> row(UUID challengeId) {
		return jdbc.queryForMap("SELECT * FROM email_verification_challenges WHERE id = ?", challengeId);
	}

	private int countRows(UUID challengeId) {
		return jdbc.queryForObject("SELECT count(*) FROM email_verification_challenges WHERE id = ?", Integer.class,
			challengeId);
	}

	private static List<Object> runConcurrently(java.util.function.Supplier<Object> action) {
		CountDownLatch start = new CountDownLatch(1);
		List<CompletableFuture<Object>> futures = List.of(1, 2).stream()
			.map(i -> CompletableFuture.supplyAsync(() -> {
				try {
					start.await(10, TimeUnit.SECONDS);
					return action.get();
				} catch (RuntimeException e) {
					return (Object) e;
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return e;
				}
			}))
			.toList();
		start.countDown();
		return futures.stream().map(CompletableFuture::join).toList();
	}

	private static void assertError(Runnable action, ErrorCode errorCode) {
		assertThatThrownBy(action::run)
			.isInstanceOfSatisfying(BusinessException.class, e -> assertThat(e.getErrorCode()).isEqualTo(errorCode));
	}

	private static String wrongCode(String code) {
		return code.equals("000000") ? "000001" : "000000";
	}

	private static String uniqueEmail() {
		return "user-" + UUID.randomUUID() + "@sai42.kr";
	}
}
