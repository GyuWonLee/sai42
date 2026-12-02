package a509.sai42.auth.verification;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import jakarta.persistence.LockModeType;

interface EmailVerificationChallengeRepository extends JpaRepository<EmailVerificationChallenge, UUID> {

	/**
	 * 이메일의 소비되지 않은 challenge를 잠근다(uqx_email_challenges_pending로 최대 1건).
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("""
		select c from EmailVerificationChallenge c
		where c.emailFp = :emailFp and c.purpose = :purpose and c.consumedAt is null
		""")
	Optional<EmailVerificationChallenge> findActiveForUpdate(@Param("emailFp") String emailFp,
		@Param("purpose") String purpose);

	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select c from EmailVerificationChallenge c where c.id = :id")
	Optional<EmailVerificationChallenge> findByIdForUpdate(@Param("id") UUID id);

	/**
	 * 절대 수명(30분)이 지난 challenge를 한 번에 batch만큼 지운다. 소비된 challenge도 절대 수명 안에서만 의미가 있다
	 * (같은 가입의 재요청은 멱등 기록이 처리한다).
	 */
	@Modifying
	@Query(value = """
		DELETE FROM email_verification_challenges
		WHERE id IN (SELECT id FROM email_verification_challenges WHERE absolute_expires_at < :now LIMIT :batchSize)
		""", nativeQuery = true)
	int deleteExpired(@Param("now") Instant now, @Param("batchSize") int batchSize);
}
