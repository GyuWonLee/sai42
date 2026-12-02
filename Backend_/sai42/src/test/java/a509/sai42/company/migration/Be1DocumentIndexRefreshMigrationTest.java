package a509.sai42.company.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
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
 * 기업 문서 색인 만료 전 재등록(V202611120900_01): 075 문서별 AI 번호·색인 대상·재파싱 칸의 제약과 REFRESHING 상태,
 * 077 AI에 보낸 번호의 문서 안 중복 금지.
 */
@IntegrationTest
class Be1DocumentIndexRefreshMigrationTest {

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	CompanyRepository companies;

	@Autowired
	UserRepository users;

	@Autowired
	TransactionTemplate tx;

	private UUID documentId;

	@BeforeEach
	void setUp() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		tx.executeWithoutResult(s -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		UUID companyId = companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
		UUID userId = users.save(User.signUp("index-" + UUID.randomUUID() + "@sai42.co.kr", "회원", "hash", Instant.now()))
			.getId();
		documentId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name, uploaded_at,
			    document_status, index_status)
			VALUES (?, ?, ?, 'PROJECT_EVIDENCE', '실적.pdf', now(), 'PROCESSED', 'READY')
			""", documentId, companyId, userId);
	}

	@Test
	void 새_칸의_기본값은_번호_0_실패_0이고_나머지는_비어_있다() {
		assertThat(jdbc.queryForMap("""
			SELECT ai_attempt_seq, index_refresh_failures, index_source_ai_job_id, index_expires_at, index_refresh_service_job_id
			FROM company_documents WHERE id = ?
			""", documentId)).containsEntry("ai_attempt_seq", 0).containsEntry("index_refresh_failures", 0)
			.containsEntry("index_source_ai_job_id", null).containsEntry("index_expires_at", null)
			.containsEntry("index_refresh_service_job_id", null);
	}

	@Test
	void 재파싱_중일_때만_재파싱_작업_번호_시작_시각이_있다() {
		jdbc.update("""
			UPDATE company_documents SET index_status = 'REFRESHING', index_refresh_service_job_id = ?,
			    index_refresh_attempt_no = 4, index_refresh_started_at = now()
			WHERE id = ?
			""", UUID.randomUUID(), documentId);
		jdbc.update("UPDATE company_documents SET index_refresh_ai_job_id = 'apj-1' WHERE id = ?", documentId);

		// 상태만 바꾸고 재파싱 칸을 비우지 않으면 거절
		assertThatThrownBy(() -> jdbc.update("UPDATE company_documents SET index_status = 'QUEUED' WHERE id = ?", documentId))
			.isInstanceOf(DataAccessException.class);
		// 재파싱 칸 짝이 안 맞으면 거절
		assertThatThrownBy(() -> jdbc.update(
			"UPDATE company_documents SET index_refresh_started_at = NULL WHERE id = ?", documentId))
			.isInstanceOf(DataAccessException.class);
		// 함께 비우면 된다
		jdbc.update("""
			UPDATE company_documents SET index_status = 'QUEUED', index_refresh_service_job_id = NULL,
			    index_refresh_attempt_no = NULL, index_refresh_ai_job_id = NULL, index_refresh_started_at = NULL
			WHERE id = ?
			""", documentId);
		// 재파싱 중이 아닌데 재파싱 칸만 채우면 거절
		assertThatThrownBy(() -> jdbc.update("""
			UPDATE company_documents SET index_refresh_service_job_id = ?, index_refresh_attempt_no = 5,
			    index_refresh_started_at = now()
			WHERE id = ?
			""", UUID.randomUUID(), documentId)).isInstanceOf(DataAccessException.class);
	}

	@Test
	void 색인_대상은_작업_ID와_번호를_함께_두고_번호는_양수다() {
		jdbc.update("UPDATE company_documents SET index_source_ai_job_id = 'apj-1', index_source_attempt_no = 2 WHERE id = ?",
			documentId);

		assertThatThrownBy(() -> jdbc.update("UPDATE company_documents SET index_source_attempt_no = NULL WHERE id = ?",
			documentId)).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("UPDATE company_documents SET index_source_attempt_no = 0 WHERE id = ?",
			documentId)).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("UPDATE company_documents SET ai_attempt_seq = -1 WHERE id = ?", documentId))
			.isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> jdbc.update("UPDATE company_documents SET index_refresh_failures = -1 WHERE id = ?",
			documentId)).isInstanceOf(DataAccessException.class);
	}

	@Test
	void AI에_보낸_번호는_같은_문서_안에서_겹치지_않는다() {
		run(1, 1);
		run(2, null);
		run(3, null);

		assertThatThrownBy(() -> run(4, 1)).isInstanceOf(DataAccessException.class);
		assertThatThrownBy(() -> run(5, 0)).isInstanceOf(DataAccessException.class);
	}

	private void run(int attemptNo, Integer aiAttemptNo) {
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no, content_version,
			    file_hash, extraction_version, ai_attempt_no)
			VALUES (?, ?, 'CANCELLED', ?, 1, 'hash', ?, ?)
			""", IdGenerator.newId(), documentId, attemptNo, attemptNo, aiAttemptNo);
	}
}
