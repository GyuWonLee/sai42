package a509.sai42.auth.verification;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import a509.sai42.common.entity.BaseEntity;
import a509.sai42.common.entity.IdGenerator;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

/**
 * 가입 이메일 인증 challenge(API 명세 6.1). 이메일·코드·proof 원문 대신 HMAC만 갖는다.
 * 상태 변경은 행을 잠근 트랜잭션 안에서만 한다(EmailVerificationService).
 */
@Entity
@Table(name = "email_verification_challenges")
public class EmailVerificationChallenge extends BaseEntity<UUID> {

	static final String DIGEST_KEY_VERSION = "1";

	@Id
	private UUID id;

	@Column(name = "email_fp", nullable = false, updatable = false)
	private String emailFp;

	@Column(nullable = false, updatable = false)
	private String purpose;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false)
	private State state;

	@Column(name = "code_digest")
	private String codeDigest;

	@Column(name = "code_version", nullable = false)
	private long codeVersion;

	@Column(name = "digest_key_version", nullable = false)
	private String digestKeyVersion;

	@Column(name = "failure_count", nullable = false)
	private int failureCount;

	@Column(name = "code_expires_at", nullable = false)
	private Instant codeExpiresAt;

	@Column(name = "resend_available_at", nullable = false)
	private Instant resendAvailableAt;

	@Column(name = "absolute_expires_at", nullable = false, updatable = false)
	private Instant absoluteExpiresAt;

	@Column(name = "verified_at")
	private Instant verifiedAt;

	@Column(name = "proof_digest")
	private String proofDigest;

	@Column(name = "proof_expires_at")
	private Instant proofExpiresAt;

	@Column(name = "consumed_at")
	private Instant consumedAt;

	@Version
	@Column(nullable = false)
	private long version;

	protected EmailVerificationChallenge() {
	}

	private EmailVerificationChallenge(String emailFp, ChallengePurpose purpose, Instant now, Duration codeTtl,
		Duration resendCooldown, Duration challengeTtl) {
		this.id = IdGenerator.newId();
		this.emailFp = emailFp;
		this.purpose = purpose.code();
		this.state = State.ISSUED;
		this.codeVersion = 1;
		this.digestKeyVersion = DIGEST_KEY_VERSION;
		this.absoluteExpiresAt = now.plus(challengeTtl);
		this.codeExpiresAt = earlier(now.plus(codeTtl), absoluteExpiresAt);
		this.resendAvailableAt = now.plus(resendCooldown);
	}

	/**
	 * 새 challenge. 코드 다이제스트는 ID·codeVersion이 정해진 뒤 assignCode로 넣는다.
	 */
	static EmailVerificationChallenge issue(String emailFp, ChallengePurpose purpose, Instant now, Duration codeTtl,
		Duration resendCooldown, Duration challengeTtl) {
		return new EmailVerificationChallenge(emailFp, purpose, now, codeTtl, resendCooldown, challengeTtl);
	}

	void assignCode(String codeDigest) {
		this.codeDigest = codeDigest;
	}

	/**
	 * 재발송: 이전 코드를 무효로 하고 새 codeVersion을 연다. 실패 횟수·절대 수명은 그대로 둔다.
	 */
	void reissueCode(Instant now, Duration codeTtl, Duration resendCooldown) {
		this.codeVersion++;
		this.codeDigest = null;
		this.codeExpiresAt = earlier(now.plus(codeTtl), absoluteExpiresAt);
		this.resendAvailableAt = now.plus(resendCooldown);
	}

	/**
	 * 메일 발송 실패. 코드 만료 시각을 지금으로 당겨 그 코드로 확인할 수 없게 한다(ERD 151: ISSUED는 코드 다이제스트를 유지).
	 * 그 사이 재발송으로 코드가 바뀌었으면 새 코드는 건드리지 않는다.
	 */
	boolean invalidateCodeIfCurrent(long sentCodeVersion, Instant now) {
		if (state != State.ISSUED || codeVersion != sentCodeVersion) {
			return false;
		}
		this.codeExpiresAt = earlier(now, codeExpiresAt);
		return true;
	}

	/**
	 * 틀린 코드. maxFailures번째 실패에서 잠그고 코드를 지운다.
	 *
	 * @return 이번 실패로 잠겼으면 true
	 */
	boolean recordFailure(int maxFailures) {
		this.failureCount++;
		if (failureCount >= maxFailures) {
			this.state = State.LOCKED;
			this.codeDigest = null;
			return true;
		}
		return false;
	}

	void markVerified(Instant now, String proofDigest, Duration proofTtl) {
		this.state = State.VERIFIED;
		this.codeDigest = null;
		this.verifiedAt = now;
		this.proofDigest = proofDigest;
		this.proofExpiresAt = earlier(now.plus(proofTtl), absoluteExpiresAt);
	}

	void consume(Instant now) {
		this.consumedAt = now;
	}

	boolean isExpired(Instant now) {
		return !now.isBefore(absoluteExpiresAt);
	}

	boolean isCodeUsable(Instant now) {
		return state == State.ISSUED && codeDigest != null && now.isBefore(codeExpiresAt) && !isExpired(now);
	}

	/**
	 * 가입에 쓸 수 있는 확인 완료 상태(proof 기한·절대 수명 안, 미소비).
	 */
	boolean isUsableVerified(Instant now) {
		return state == State.VERIFIED && consumedAt == null && now.isBefore(proofExpiresAt) && !isExpired(now);
	}

	private static Instant earlier(Instant a, Instant b) {
		return a.isBefore(b) ? a : b;
	}

	@Override
	public UUID getId() {
		return id;
	}

	String getEmailFp() {
		return emailFp;
	}

	/** 이 이메일·용도의 challenge인지(다른 용도의 코드로 확인·소비하지 못하게 모든 조회가 거친다). */
	boolean belongsTo(String emailFp, ChallengePurpose purpose) {
		return this.emailFp.equals(emailFp) && this.purpose.equals(purpose.code());
	}

	State getState() {
		return state;
	}

	String getCodeDigest() {
		return codeDigest;
	}

	long getCodeVersion() {
		return codeVersion;
	}

	int getFailureCount() {
		return failureCount;
	}

	Instant getCodeExpiresAt() {
		return codeExpiresAt;
	}

	Instant getResendAvailableAt() {
		return resendAvailableAt;
	}

	Instant getAbsoluteExpiresAt() {
		return absoluteExpiresAt;
	}

	Instant getVerifiedAt() {
		return verifiedAt;
	}

	String getProofDigest() {
		return proofDigest;
	}

	Instant getProofExpiresAt() {
		return proofExpiresAt;
	}

	Instant getConsumedAt() {
		return consumedAt;
	}

	enum State {
		ISSUED,
		VERIFIED,
		LOCKED
	}
}
