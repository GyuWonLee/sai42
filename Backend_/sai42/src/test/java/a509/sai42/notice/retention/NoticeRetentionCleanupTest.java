package a509.sai42.notice.retention;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * BE1 122 탈퇴·이탈 기업 정리용 BE2 함수 3개(2026-11-06 협의)를 실제 DB로 확인한다.
 */
@IntegrationTest
class NoticeRetentionCleanupTest {

	private static final Instant T = Instant.parse("2026-11-06T01:00:00Z");

	@Autowired
	NoticeUserDataCleanup userCleanup;

	@Autowired
	ChecklistDocumentLinkReleaser linkReleaser;

	@Autowired
	CompanyNoticeDataCleanup companyCleanup;

	@Autowired
	TransactionTemplate tx;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 탈퇴한_사용자의_숨김_열람_기록만_지우고_같은_기업_다른_사용자와_저장_공고는_남긴다() {
		UUID company = company();
		UUID leaving = user();
		UUID staying = user();
		UUID opportunity = opportunity();
		noticeState(leaving, company, opportunity);
		noticeState(leaving, company, opportunity());
		noticeState(staying, company, opportunity);
		saved(company, leaving, opportunity);

		Integer deleted = tx.execute(status -> userCleanup.deleteForWithdrawnUser(leaving));

		assertThat(deleted).isEqualTo(2);
		assertThat(count("user_notice_states", "user_id", leaving)).isZero();
		assertThat(count("user_notice_states", "user_id", staying)).isEqualTo(1);
		assertThat(count("saved_opportunities", "saved_by_user_id", leaving)).isEqualTo(1);
		Integer again = tx.execute(status -> userCleanup.deleteForWithdrawnUser(leaving));
		assertThat(again).isZero();
	}

	@Test
	void 문서_삭제시_살아_있는_연결만_RELEASED로_바꾸고_다시_불러도_바뀌지_않는다() {
		UUID company = company();
		UUID user = user();
		UUID document = companyDocument(company, user);
		UUID checklist = checklist(company, opportunity());
		// 같은 항목·문서의 살아 있는 연결은 하나뿐(uqx_checklist_document_links_live)이라 항목을 나눈다
		UUID proposed = link(checklistItem(checklist), document, "PROPOSED", null);
		UUID confirmed = link(checklistItem(checklist), document, "CONFIRMED", user);
		UUID rejected = link(checklistItem(checklist), document, "REJECTED", null);

		Integer released = tx.execute(status -> linkReleaser.releaseByCompanyDocument(document, T));

		assertThat(released).isEqualTo(2);
		assertThat(status(proposed)).isEqualTo("RELEASED");
		assertThat(status(confirmed)).isEqualTo("RELEASED");
		assertThat(status(rejected)).isEqualTo("REJECTED");
		Integer again = tx.execute(status -> linkReleaser.releaseByCompanyDocument(document, T.plusSeconds(60)));
		assertThat(again).isZero();
	}

	@Test
	void 기업_정리는_저장_준비_체크리스트와_하위_기록을_모두_지우고_다른_기업은_건드리지_않는다() {
		UUID company = company();
		UUID other = company();
		UUID user = user();
		UUID opportunity = opportunity();
		UUID checklist = checklist(company, opportunity);
		UUID item = checklistItem(checklist);
		link(item, companyDocument(company, user), "CONFIRMED", user);
		saved(company, user, opportunity);
		noticeState(user, company, opportunity);
		UUID otherChecklist = checklist(other, opportunity);
		saved(other, user, opportunity);
		memo(company, user, opportunity, false);
		memo(company, user, opportunity, true);
		memo(other, user, opportunity, false);

		CompanyNoticeDataCleanup.Summary summary = tx.execute(status -> companyCleanup.purgeCompany(company));

		assertThat(summary.memos()).isEqualTo(2);
		assertThat(count("company_notice_memos", "company_id", company)).isZero();
		assertThat(count("company_notice_memos", "company_id", other)).isEqualTo(1);
		assertThat(summary.savedNotices()).isEqualTo(1);
		assertThat(summary.checklists()).isEqualTo(1);
		assertThat(summary.checklistItems()).isEqualTo(1);
		assertThat(summary.checklistRecords()).isGreaterThanOrEqualTo(1);
		assertThat(summary.noticeStates()).isEqualTo(1);
		assertThat(count("application_checklists", "company_id", company)).isZero();
		assertThat(count("saved_opportunities", "company_id", company)).isZero();
		assertThat(count("application_checklists", "id", otherChecklist)).isEqualTo(1);
		assertThat(count("saved_opportunities", "company_id", other)).isEqualTo(1);
		// 공고 자체는 남는다
		assertThat(count("opportunity", "id", opportunity)).isEqualTo(1);
		CompanyNoticeDataCleanup.Summary again = tx.execute(status -> companyCleanup.purgeCompany(company));
		assertThat(again).isEqualTo(new CompanyNoticeDataCleanup.Summary(0, 0, 0, 0, 0, 0, 0));
	}

	@Test
	void 탈퇴_정리는_그_사람이_쓴_팀_메모를_지우지_않는다() {
		UUID company = company();
		UUID leaving = user();
		UUID opportunity = opportunity();
		memo(company, leaving, opportunity, false);

		tx.execute(status -> userCleanup.deleteForWithdrawnUser(leaving));

		assertThat(count("company_notice_memos", "author_user_id", leaving)).isEqualTo(1);
	}

	private void memo(UUID company, UUID author, UUID opportunity, boolean deleted) {
		jdbc.update("""
			INSERT INTO company_notice_memos (id, company_id, opportunity_id, author_user_id, body, deleted_at)
			VALUES (?, ?, ?, ?, '메모', CASE WHEN ? THEN now() END)
			""", UUID.randomUUID(), company, opportunity, author, deleted);
	}

	@Test
	void 호출자_트랜잭션_없이는_거절한다() {
		assertThatThrownBy(() -> userCleanup.deleteForWithdrawnUser(UUID.randomUUID()))
			.isInstanceOf(IllegalTransactionStateException.class);
		assertThatThrownBy(() -> linkReleaser.releaseByCompanyDocument(UUID.randomUUID(), T))
			.isInstanceOf(IllegalTransactionStateException.class);
		assertThatThrownBy(() -> companyCleanup.purgeCompany(UUID.randomUUID()))
			.isInstanceOf(IllegalTransactionStateException.class);
	}

	// ---- 도우미 ----

	private int count(String table, String column, UUID value) {
		return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + column + " = ?", Integer.class, value);
	}

	private String status(UUID link) {
		return jdbc.queryForObject("SELECT link_status FROM checklist_document_links WHERE id = ?", String.class, link);
	}

	private UUID company() {
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')", id,
			String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L)));
		return id;
	}

	private UUID user() {
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role, account_status,
			                   email_verified_at)
			VALUES (?, ?, 'example.com', '테스트 사용자', 'hash', 'USER', 'ACTIVE', now())
			""", id, id + "@example.com");
		return id;
	}

	private UUID opportunity() {
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO opportunity (id, source_system, first_seen_at, last_seen_at, record_status, opportunity_kind, unit_type,
			                         source_record_key, source_unit_key)
			VALUES (?, 'G2B', now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
			""", id, UUID.randomUUID().toString());
		return id;
	}

	private UUID revision(UUID opportunity) {
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version, structure_version,
			    input_hash, canonical_hash, canonical_payload, input_source_refs_json, input_components_json, quality_state_json,
			    overall_status, current_transition_seq, history_completeness, revision_status)
			VALUES (?, ?, (SELECT COALESCE(MAX(revision_no), 0) + 1 FROM opportunity_revision WHERE opportunity_id = ?),
			        '테스트 공고', '1', 'v1', ?, 'canonical', '{}'::jsonb, '[]'::jsonb,
			        '{"schema":"1","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
			        '{"collection_status":"SUCCEEDED","extraction_status":"RUNNING","normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
			        'NOT_READY', 1, 'COMPLETE', 'DRAFT')
			""", id, opportunity, opportunity, UUID.randomUUID().toString());
		return id;
	}

	private void noticeState(UUID user, UUID company, UUID opportunity) {
		jdbc.update("""
			INSERT INTO user_notice_states (user_id, company_id, opportunity_id, last_opened_at) VALUES (?, ?, ?, now())
			""", user, company, opportunity);
	}

	private void saved(UUID company, UUID user, UUID opportunity) {
		jdbc.update("""
			INSERT INTO saved_opportunities (id, company_id, saved_by_user_id, opportunity_id, saved_at, is_active, is_test_data)
			VALUES (?, ?, ?, ?, now(), true, false)
			""", UUID.randomUUID(), company, user, opportunity);
	}

	private UUID checklist(UUID company, UUID opportunity) {
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO application_checklists (id, company_id, opportunity_id, checklist_status, started_at, is_active,
			    readiness_status, readiness_basis_json, lock_version, current_opportunity_revision_id)
			VALUES (?, ?, ?, 'IN_PROGRESS', now(), true, 'NOT_VERIFIED', '{}'::jsonb, 0, ?)
			""", id, company, opportunity, revision(opportunity));
		return id;
	}

	private UUID checklistItem(UUID checklist) {
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO application_checklist_items (id, application_checklist_id, origin_opportunity_revision_id, item_key,
			    item_type, title, is_required, completion_status, validity_status, review_required, display_order,
			    version_mapping_json, creation_source)
			SELECT ?, c.id, c.current_opportunity_revision_id, ?, 'SUBMISSION_DOCUMENT', '사업자등록증', true,
			       'NOT_STARTED', 'VALID', false, 0, '{}'::jsonb, 'NOTICE'
			FROM application_checklists c WHERE c.id = ?
			""", id, "item-" + id, checklist);
		return id;
	}

	private UUID companyDocument(UUID company, UUID user) {
		UUID file = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO company_file_objects (id, content_hash, hash_algorithm, byte_size, storage_status,
			                                  retention_policy_version, file_format)
			VALUES (?, 'hash', 'SHA-256', 1024, 'STORED', 'v1', 'PDF')
			""", file);
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
			                               original_name, uploaded_at, document_status)
			VALUES (?, ?, ?, ?, 'CERTIFICATE', '인증서.pdf', now(), 'UPLOADED')
			""", id, company, user, file);
		return id;
	}

	private UUID link(UUID item, UUID document, String status, UUID confirmedBy) {
		UUID id = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO checklist_document_links (id, application_checklist_item_id, company_document_id, confirmed_by_user_id,
			                                      link_status, proposed_at, confirmed_at)
			VALUES (?, ?, ?, ?, ?, now(), CASE WHEN ? = 'CONFIRMED' THEN now() END)
			""", id, item, document, confirmedBy, status, status);
		return id;
	}
}
