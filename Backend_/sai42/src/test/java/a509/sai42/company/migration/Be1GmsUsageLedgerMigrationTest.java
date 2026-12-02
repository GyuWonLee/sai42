package a509.sai42.company.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.CompanyRepository;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 기업 문서 값 추출 GMS 사용량 장부(V202611111300_01): 하루 합계 음수 금지, 호출 기록은 예약 1개·결과 1개, 환급은 0, 추가 전용,
 * 077 대기 사유 값 목록.
 */
@IntegrationTest
class Be1GmsUsageLedgerMigrationTest {

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	CompanyRepository companies;

	@Autowired
	UserRepository users;

	@Autowired
	TransactionTemplate tx;

	private UUID runId;
	private UUID documentId;

	@BeforeEach
	void setUp() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		tx.executeWithoutResult(s -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		UUID companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
		UUID userId = users.save(User.signUp("gms-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "hash", Instant.now()))
			.getId();
		documentId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name, uploaded_at,
			    document_status)
			VALUES (?, ?, ?, 'PROJECT_EVIDENCE', '실적.pdf', now(), 'PROCESSING')
			""", documentId, companyId, userId);
		runId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no, content_version,
			    file_hash, extraction_version)
			VALUES (?, ?, 'PROCESSING', 1, 1, 'hash', 1)
			""", runId, documentId);
	}

	@Test
	void 하루_합계는_음수가_될_수_없다() {
		LocalDate day = LocalDate.of(2099, 1, ThreadLocalRandom.current().nextInt(1, 28));
		jdbc.update("DELETE FROM be1_gms_daily_usage WHERE usage_date = ?", day);
		jdbc.update("INSERT INTO be1_gms_daily_usage (usage_date, reserved_credits, used_credits) VALUES (?, 10, 5)", day);

		assertThatThrownBy(() -> jdbc.update(
			"UPDATE be1_gms_daily_usage SET reserved_credits = -1 WHERE usage_date = ?", day))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update(
			"UPDATE be1_gms_daily_usage SET used_credits = -1 WHERE usage_date = ?", day))
			.isInstanceOf(DataAccessException.class);
	}

	@Test
	void 호출마다_예약_하나와_결과_하나만_남고_환급은_0이다() {
		UUID call = UUID.randomUUID();
		event(call, "RESERVED", "800.000");
		assertThatThrownBy(() -> event(call, "RESERVED", "800.000")).isInstanceOf(DataAccessException.class);
		event(call, "SETTLED", "412.500");
		assertThatThrownBy(() -> event(call, "UNCONFIRMED", "800.000")).isInstanceOf(DataAccessException.class);

		UUID other = UUID.randomUUID();
		event(other, "RESERVED", "800.000");
		assertThatThrownBy(() -> event(other, "RELEASED", "1.000")).isInstanceOf(DataAccessException.class);
		event(other, "RELEASED", "0");
		assertThatThrownBy(() -> event(UUID.randomUUID(), "UNKNOWN", "1")).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> event(UUID.randomUUID(), "RESERVED", "-1")).isInstanceOf(DataAccessException.class);
	}

	@Test
	void 호출_기록은_고치거나_지울_수_없다() {
		UUID call = UUID.randomUUID();
		event(call, "RESERVED", "800.000");

		assertThatThrownBy(() -> jdbc.update("UPDATE be1_gms_usage_events SET credits = 0 WHERE call_id = ?", call))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("DELETE FROM be1_gms_usage_events WHERE call_id = ?", call))
			.isInstanceOf(DataAccessException.class);
	}

	@Test
	void 추출_시도의_대기_사유는_정한_값만_된다() {
		jdbc.update("UPDATE company_document_extraction_runs SET wait_reason = 'GMS_DAILY_LIMIT' WHERE id = ?", runId);
		jdbc.update("UPDATE company_document_extraction_runs SET wait_reason = NULL WHERE id = ?", runId);

		assertThatThrownBy(() -> jdbc.update(
			"UPDATE company_document_extraction_runs SET wait_reason = 'OTHER' WHERE id = ?", runId))
			.isInstanceOf(DataAccessException.class);
		assertThat(jdbc.queryForObject("SELECT wait_reason FROM company_document_extraction_runs WHERE id = ?",
			String.class, runId)).isNull();
	}

	private void event(UUID call, String type, String credits) {
		jdbc.update("""
			INSERT INTO be1_gms_usage_events (id, call_id, event_type, extraction_run_id, company_document_id,
			    content_version, usage_date, model, price_version, credits)
			VALUES (?, ?, ?, ?, ?, 1, DATE '2099-01-01', 'gpt-test', 'test-1', CAST(? AS numeric))
			""", IdGenerator.newId(), call, type, runId, documentId, credits);
	}
}
