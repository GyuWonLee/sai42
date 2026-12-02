package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * BE2 → BE1 FK(V202610281917_02)를 검증한다. 대상은 BE1 companies·users·company_evidence·company_documents의 PK다.
 */
@IntegrationTest
class Be2ExternalForeignKeyMigrationTest {

	/** {제약 이름, 참조하는 테이블, 참조되는 BE1 테이블} */
	private static final List<List<String>> FOREIGN_KEYS = List.of(
		List.of("fk_application_checklists_company", "application_checklists", "companies"),
		List.of("fk_acl_items_assignee_user", "application_checklist_items", "users"),
		List.of("fk_acl_items_created_by_user", "application_checklist_items", "users"),
		List.of("fk_acl_item_evidence_company_evidence", "application_checklist_item_evidence", "company_evidence"),
		List.of("fk_saved_opportunities_company", "saved_opportunities", "companies"),
		List.of("fk_saved_opportunities_saved_by_user", "saved_opportunities", "users"),
		List.of("fk_checklist_document_links_company_document", "checklist_document_links", "company_documents"),
		List.of("fk_checklist_document_links_confirmed_by_user", "checklist_document_links", "users"),
		List.of("fk_checklist_item_status_events_changed_by_user", "checklist_item_status_events", "users"),
		List.of("fk_company_deadline_states_company", "company_deadline_states", "companies"),
		List.of("fk_company_deadline_states_completed_by_user", "company_deadline_states", "users"),
		List.of("fk_notice_outbox_events_company", "notice_outbox_events", "companies"),
		List.of("fk_notice_outbox_events_requested_by_user", "notice_outbox_events", "users"),
		List.of("fk_acl_verifications_verified_by_user", "application_checklist_verifications", "users"),
		List.of("fk_preparation_status_events_changed_by_user", "preparation_status_events", "users"));

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Test
	void BE1_테이블을_참조하는_FK가_ERD대로_RESTRICT로_등록된다() {
		for (List<String> foreignKey : FOREIGN_KEYS) {
			assertThat(jdbcTemplate.queryForList("""
					SELECT c.confrelid::regclass::text || ':' || c.confdeltype::text || c.confupdtype::text
					FROM pg_constraint c
					WHERE c.conname = ? AND c.conrelid = ?::regclass AND c.contype = 'f'
					""", String.class, foreignKey.get(0), foreignKey.get(1)))
				.as(foreignKey.toString())
				.containsExactly(foreignKey.get(2) + ":rr");
		}
	}

	@Test
	void BE3_분석_FK는_보류_상태라_등록되지_않는다() {
		assertThat(jdbcTemplate.queryForObject("""
				SELECT count(*) FROM pg_constraint c JOIN pg_attribute a
				  ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
				WHERE c.contype = 'f' AND c.conrelid = 'application_checklist_items'::regclass
				  AND a.attname = 'created_from_analysis_id'
				""", Integer.class)).isZero();
	}

	@Test
	void 없는_기업과_사용자로는_개인_저장을_만들_수_없다() {
		UUID opportunityId = insertOpportunity();
		UUID companyId = MigrationTestRows.insertCompany(jdbcTemplate);
		UUID userId = MigrationTestRows.insertUser(jdbcTemplate);

		insertSavedOpportunity(companyId, userId, opportunityId);
		assertThatThrownBy(() -> insertSavedOpportunity(UUID.randomUUID(), userId, insertOpportunity()))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_saved_opportunities_company");
		assertThatThrownBy(() -> insertSavedOpportunity(companyId, UUID.randomUUID(), insertOpportunity()))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_saved_opportunities_saved_by_user");
	}

	@Test
	void 공고_outbox는_기업과_요청자가_없어도_되지만_있으면_실제_행이어야_한다() {
		UUID opportunityId = insertOpportunity();

		insertOutbox(opportunityId, null, null, 1L);
		insertOutbox(opportunityId, MigrationTestRows.insertCompany(jdbcTemplate),
			MigrationTestRows.insertUser(jdbcTemplate), 2L);
		assertThatThrownBy(() -> insertOutbox(opportunityId, UUID.randomUUID(), null, 3L))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_notice_outbox_events_company");
		assertThatThrownBy(() -> insertOutbox(opportunityId, null, UUID.randomUUID(), 4L))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_notice_outbox_events_requested_by_user");
	}

	@Test
	void 기업_행이_참조되면_삭제할_수_없다() {
		UUID companyId = MigrationTestRows.insertCompany(jdbcTemplate);
		insertSavedOpportunity(companyId, MigrationTestRows.insertUser(jdbcTemplate), insertOpportunity());

		assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM companies WHERE id = ?", companyId))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	private UUID insertOpportunity() {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO opportunity (id, source_system, first_seen_at, last_seen_at, record_status, opportunity_kind,
				                         unit_type, source_record_key, source_unit_key)
				VALUES (?, 'G2B', now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
				""", id, UUID.randomUUID().toString());
		return id;
	}

	private void insertSavedOpportunity(UUID companyId, UUID userId, UUID opportunityId) {
		jdbcTemplate.update("""
				INSERT INTO saved_opportunities (id, company_id, saved_by_user_id, opportunity_id, saved_at,
				                                 is_active, is_test_data)
				VALUES (?, ?, ?, ?, now(), true, false)
				""", UUID.randomUUID(), companyId, userId, opportunityId);
	}

	private void insertOutbox(UUID opportunityId, UUID companyId, UUID requestedByUserId, long noticeVersionNo) {
		jdbcTemplate.update("""
				INSERT INTO notice_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, opportunity_id,
				                                  company_id, requested_by_user_id, data_basis, trigger_type,
				                                  change_type, source_notice_version_no, payload_json, occurred_at)
				VALUES (?, 'BE2', 'notice.version.created.v1', 'OPPORTUNITY_REVISION', gen_random_uuid(), ?, ?, ?,
				        'PUBLIC_ONLY', 'NOTICE_VERSION_CREATED', 'ADDED', ?, '{}'::jsonb, now())
				""", UUID.randomUUID(), opportunityId, companyId, requestedByUserId, noticeVersionNo);
	}
}
