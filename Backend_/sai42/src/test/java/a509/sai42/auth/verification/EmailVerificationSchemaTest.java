package a509.sai42.auth.verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 151 email_verification_challenges의 DB 제약(ERD 151 테이블 제약)이 마지막 방어선으로 동작하는지 확인한다.
 */
@IntegrationTest
class EmailVerificationSchemaTest {

	private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MICROS);

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 정상_ISSUED_VERIFIED_LOCKED_행은_들어간다() {
		insert(Row.issued());
		insert(Row.issued().verified());
		insert(Row.issued().locked());
	}

	@Test
	void ISSUED는_코드가_있어야_하고_다른_상태는_코드가_없어야_한다() {
		assertRejected(Row.issued().code(null), "ck_email_challenges_issued_code");
		assertRejected(Row.issued().code(" "), "ck_email_challenges_issued_code");
		assertRejected(Row.issued().verified().code("digest"), "ck_email_challenges_issued_code");
	}

	@Test
	void VERIFIED만_검증_값을_갖는다() {
		assertRejected(Row.issued().verified().proof(null), "ck_email_challenges_verified");
		assertRejected(Row.issued().verifiedAt(NOW), "ck_email_challenges_verified");
	}

	@Test
	void 실패_5회와_LOCKED는_함께다() {
		assertRejected(Row.issued().failures(5), "ck_email_challenges_issued_code");
		assertRejected(Row.issued().locked().failures(4), "ck_email_challenges_locked");
		assertRejected(Row.issued().locked().failures(6), "ck_email_challenges_failure_count");
	}

	@Test
	void 만료_시각은_절대_수명을_넘을_수_없다() {
		assertRejected(Row.issued().codeExpires(NOW.plusSeconds(1801)), "ck_email_challenges_expiry");
		assertRejected(Row.issued().verified().proofExpires(NOW.plusSeconds(601)), "ck_email_challenges_proof_expiry");
	}

	@Test
	void 소비는_VERIFIED이고_proof_만료_전이어야_한다() {
		insert(Row.issued().verified().consumed(NOW.plusSeconds(60)));
		assertRejected(Row.issued().verified().consumed(NOW.plusSeconds(600)), "ck_email_challenges_consumed");
	}

	@Test
	void 이메일마다_소비되지_않은_challenge는_하나이고_소비된_행은_제외한다() {
		Row first = Row.issued();
		insert(first);
		assertRejected(Row.issued().email(first.emailFp), "uqx_email_challenges_pending");

		Row consumed = Row.issued().verified().consumed(NOW.plusSeconds(60));
		insert(consumed);
		insert(Row.issued().email(consumed.emailFp));
		assertThat(jdbc.queryForObject("SELECT count(*) FROM email_verification_challenges WHERE email_fp = ?",
			Integer.class, consumed.emailFp)).isEqualTo(2);
	}

	@Test
	void 용도는_가입_인증과_비밀번호_재설정만이고_같은_이메일도_용도별로_하나씩_둘_수_있다() {
		Row signup = Row.issued();
		insert(signup);
		insert(Row.issued().email(signup.emailFp).purpose("PASSWORD_RESET"));
		assertRejected(Row.issued().email(signup.emailFp).purpose("PASSWORD_RESET"), "uqx_email_challenges_pending");
		assertRejected(Row.issued().purpose("LOGIN"), "ck_email_challenges_purpose");
	}

	private void insert(Row row) {
		jdbc.update("""
				INSERT INTO email_verification_challenges (id, created_at, email_fp, purpose, state, code_digest,
				    code_version, digest_key_version, failure_count, code_expires_at, resend_available_at,
				    absolute_expires_at, verified_at, proof_digest, proof_expires_at, consumed_at)
				VALUES (?, ?, ?, ?, ?, ?, 1, '1', ?, ?, ?, ?, ?, ?, ?, ?)
				""", UUID.randomUUID(), ts(NOW), row.emailFp, row.purpose, row.state, row.codeDigest, row.failureCount,
			ts(row.codeExpiresAt), ts(NOW.plusSeconds(60)), ts(NOW.plusSeconds(1800)), ts(row.verifiedAt),
			row.proofDigest, ts(row.proofExpiresAt), ts(row.consumedAt));
	}

	private void assertRejected(Row row, String constraintName) {
		assertThatThrownBy(() -> insert(row))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining(constraintName);
	}

	private static Timestamp ts(Instant instant) {
		return instant == null ? null : Timestamp.from(instant);
	}

	/**
	 * 행 값. 기본은 방금 발급한 ISSUED이고 각 메서드가 한 값씩 바꾼다.
	 */
	private static final class Row {

		private String emailFp = "fp-" + UUID.randomUUID();
		private String purpose = "SIGNUP_EMAIL";
		private String state = "ISSUED";
		private String codeDigest = "code-digest";
		private int failureCount;
		private Instant codeExpiresAt = NOW.plusSeconds(300);
		private Instant verifiedAt;
		private String proofDigest;
		private Instant proofExpiresAt;
		private Instant consumedAt;

		static Row issued() {
			return new Row();
		}

		Row verified() {
			state = "VERIFIED";
			codeDigest = null;
			verifiedAt = NOW;
			proofDigest = "proof-digest";
			proofExpiresAt = NOW.plusSeconds(600);
			return this;
		}

		Row locked() {
			state = "LOCKED";
			codeDigest = null;
			failureCount = 5;
			return this;
		}

		Row purpose(String value) {
			purpose = value;
			return this;
		}

		Row email(String value) {
			emailFp = value;
			return this;
		}

		Row code(String value) {
			codeDigest = value;
			return this;
		}

		Row failures(int value) {
			failureCount = value;
			return this;
		}

		Row codeExpires(Instant value) {
			codeExpiresAt = value;
			return this;
		}

		Row verifiedAt(Instant value) {
			verifiedAt = value;
			return this;
		}

		Row proof(String value) {
			proofDigest = value;
			return this;
		}

		Row proofExpires(Instant value) {
			proofExpiresAt = value;
			return this;
		}

		Row consumed(Instant value) {
			consumedAt = value;
			return this;
		}
	}
}
