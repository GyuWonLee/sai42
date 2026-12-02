package a509.sai42.company.document.processing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.company.api.CompanyDocumentIndexRecoveryRequested;
import a509.sai42.company.api.CompanyDocumentIndexRecoveryRequested.Target;
import a509.sai42.support.IntegrationTest;

/**
 * 대화 검색이 보내는 색인 복구 요청. 후보(검색 허용 문서 전체) 중 지금도 같은 색인이고 조건에 맞는 문서만 다음 시각을 당긴다.
 * 실제 DB를 쓰고, 색인을 켠 설정으로 수신부를 직접 만든다(기본 설정은 꺼져 있다).
 */
@IntegrationTest
class DocumentIndexRecoveryListenerTest {

	private static final Instant LATER = Instant.now().plus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.SECONDS);

	@Autowired
	DocumentIndexRefreshRepository refreshes;

	@Autowired
	TransactionTemplate transactions;

	@Autowired
	ProcessingWrites writes;

	@Autowired
	DocumentProcessingProperties defaults;

	@Autowired
	ApplicationEventPublisher events;

	@Autowired
	JdbcTemplate jdbc;

	private DocumentIndexRecoveryListener listener;
	private UUID companyId;

	@BeforeEach
	void setUp() {
		DocumentProcessingProperties enabled = new DocumentProcessingProperties(defaults.pollInterval(),
			defaults.signedUrlTtl(), defaults.lease(), defaults.maxAttempts(), defaults.maxModelCalls(),
			defaults.retryBackoff(), defaults.processingTimeout(), defaults.batchSize(), true,
			defaults.indexRetryBackoff(), defaults.indexRefreshBefore(), defaults.extractionEnabled());
		listener = new DocumentIndexRecoveryListener(refreshes, transactions, writes, enabled);
		companyId = insertCompany();
	}

	@Test
	void 만료_알림은_만료가_다가온_등록_완료_문서만_재파싱을_당기고_나머지_후보는_그대로_둔다() {
		// 실패 뒤 다시 할 시각을 기다리는 만료 임박 문서
		UUID soon = document("READY", "idx-1", Instant.now().plus(2, ChronoUnit.HOURS), LATER);
		UUID far = document("READY", "idx-2", Instant.now().plus(5, ChronoUnit.DAYS), LATER);
		UUID changed = document("READY", "idx-new", Instant.now().plus(2, ChronoUnit.HOURS), LATER);
		UUID queued = document("QUEUED", null, null, LATER);

		listener.onRecoveryRequested(event("RESULT_EXPIRED", target(soon, "idx-1"), target(far, "idx-2"),
			target(changed, "idx-old"), target(queued, null)));

		assertThat(nextAt(soon)).isBefore(Instant.now().plusSeconds(1));
		assertThat(nextAt(far)).isEqualTo(LATER);
		assertThat(nextAt(changed)).as("검색이 본 색인 버전과 다르면 이미 바뀐 색인").isEqualTo(LATER);
		assertThat(nextAt(queued)).isEqualTo(LATER);
	}

	@Test
	void 색인_없음_알림은_등록_전_문서의_등록만_당기고_멈춘_문서와_등록된_문서는_그대로_둔다() {
		UUID queued = document("QUEUED", null, null, LATER);
		UUID failed = document("FAILED", null, null, LATER);
		UUID stopped = document("FAILED", null, null, null);
		UUID ready = document("READY", "idx-1", LATER, LATER);
		UUID otherCompany = document("QUEUED", null, null, LATER);
		jdbc.update("UPDATE company_documents SET company_id = ? WHERE id = ?", insertCompany(), otherCompany);

		listener.onRecoveryRequested(event("AI_INDEX_NOT_READY", target(queued, null), target(failed, null),
			target(stopped, null), target(ready, "idx-1"), target(otherCompany, null)));

		assertThat(nextAt(queued)).isBefore(Instant.now().plusSeconds(1));
		assertThat(nextAt(failed)).isBefore(Instant.now().plusSeconds(1));
		assertThat(nextAt(stopped)).isNull();
		assertThat(nextAt(ready)).isEqualTo(LATER);
		assertThat(nextAt(otherCompany)).as("다른 기업 문서는 건드리지 않는다").isEqualTo(LATER);
	}

	@Test
	void 지운_문서와_다른_내용_버전과_모르는_오류_코드는_무시한다() {
		UUID deleted = document("QUEUED", null, null, LATER);
		jdbc.update("""
			UPDATE company_documents SET document_status = 'DELETED', deleted_at = now(), deletion_reason = 'USER_DELETED'
			WHERE id = ?
			""", deleted);
		UUID versioned = document("QUEUED", null, null, LATER);

		listener.onRecoveryRequested(event("AI_INDEX_NOT_READY", target(deleted, null),
			new Target(versioned, 2, null)));
		listener.onRecoveryRequested(event("SOMETHING_ELSE", target(versioned, null)));

		assertThat(nextAt(deleted)).isEqualTo(LATER);
		assertThat(nextAt(versioned)).isEqualTo(LATER);
	}

	@Test
	void 색인이_꺼져_있으면_실제_이벤트를_받아도_아무것도_하지_않고_오류를_내지_않는다() {
		UUID queued = document("QUEUED", null, null, LATER);

		assertThatCode(() -> events.publishEvent(event("AI_INDEX_NOT_READY", target(queued, null))))
			.doesNotThrowAnyException();

		assertThat(defaults.indexEnabled()).isFalse();
		assertThat(nextAt(queued)).isEqualTo(LATER);
	}

	private CompanyDocumentIndexRecoveryRequested event(String code, Target... targets) {
		return new CompanyDocumentIndexRecoveryRequested(companyId, List.of(targets), code);
	}

	private static Target target(UUID document, String indexVersion) {
		return new Target(document, 1, indexVersion);
	}

	private Instant nextAt(UUID document) {
		Timestamp at = jdbc.queryForObject("SELECT index_next_retry_at FROM company_documents WHERE id = ?", Timestamp.class,
			document);
		return at == null ? null : at.toInstant();
	}

	private UUID document(String indexStatus, String indexVersion, Instant expiresAt, Instant nextAt) {
		UUID user = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
			                   account_status, email_verified_at)
			VALUES (?, ?, 'sai42.kr', '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
			""", user, "user-" + user + "@sai42.kr");
		UUID document = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name, uploaded_at,
			                               document_status, index_status, index_version, index_expires_at, index_next_retry_at)
			VALUES (?, ?, ?, 'PORTFOLIO', '자료', now(), 'PROCESSED', ?, ?, ?, ?)
			""", document, companyId, user, indexStatus, indexVersion, expiresAt == null ? null : Timestamp.from(expiresAt),
			nextAt == null ? null : Timestamp.from(nextAt));
		return document;
	}

	private UUID insertCompany() {
		UUID id = IdGenerator.newId();
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')", id,
			brn);
		return id;
	}
}
