package a509.sai42.notice.preparation;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.user.UserDisplayNames;

/**
 * 준비(107 application_checklists)·항목(108)·항목 상태 이력(109 checklist_item_status_events)·제출 확인(143)·준비 상태 이력(150)·
 * 보관 자료 연결(checklist_document_links) 읽기·쓰기. 잠금·검증 순서는 {@link PreparationService}가 정한다.
 */
@Repository
class PreparationRepository {

	private final NamedParameterJdbcTemplate jdbc;

	PreparationRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 담당자 표시 이름(BE1 공용 표기 {@link UserDisplayNames}: 탈퇴한 회원은 "탈퇴한 회원"). 없는 회원은 빠진다. */
	Map<UUID, String> displayNames(Collection<UUID> userIds) {
		Map<UUID, String> names = new HashMap<>();
		if (userIds.isEmpty()) {
			return names;
		}
		jdbc.query("SELECT u.id, " + UserDisplayNames.sql("u") + " AS name FROM users u WHERE u.id IN (:ids)",
			new MapSqlParameterSource("ids", userIds), rs -> {
				names.put(rs.getObject("id", UUID.class), rs.getString("name"));
			});
		return names;
	}

	// ---- 대상 공고 ----

	Optional<Opportunity> findOpportunity(UUID id) {
		return jdbc.query("""
			SELECT o.id, o.unit_type, o.record_status,
			       (SELECT r.id FROM opportunity_revision r WHERE r.opportunity_id = o.id AND r.revision_status = 'FINALIZED'
			        ORDER BY r.revision_no DESC LIMIT 1) AS current_revision_id
			FROM opportunity o WHERE o.id = :id
			""", new MapSqlParameterSource("id", id), (rs, n) -> new Opportunity(rs.getObject("id", UUID.class),
			rs.getString("unit_type"), rs.getString("record_status"), rs.getObject("current_revision_id", UUID.class)))
			.stream().findFirst();
	}

	/** 공고 버전에 달린 신청 단위(002) id 목록. */
	List<UUID> unitsOf(UUID announcementRevisionId) {
		return jdbc.queryForList("""
			SELECT r.opportunity_id FROM opportunity_revision r JOIN opportunity o ON o.id = r.opportunity_id
			WHERE r.parent_opportunity_revision_id = :rev AND o.unit_type = 'APPLICATION_UNIT'
			ORDER BY o.source_unit_key
			""", new MapSqlParameterSource("rev", announcementRevisionId), UUID.class);
	}

	/** 단위 버전의 부모 공고(ANNOUNCEMENT 002) id. 부모가 없으면 empty. */
	Optional<UUID> announcementOfUnitRevision(UUID unitRevisionId) {
		return jdbc.queryForList("""
			SELECT p.opportunity_id FROM opportunity_revision r JOIN opportunity_revision p ON p.id = r.parent_opportunity_revision_id
			WHERE r.id = :rev
			""", new MapSqlParameterSource("rev", unitRevisionId), UUID.class).stream().findFirst();
	}

	// ---- 준비(107) ----

	Optional<UUID> insertChecklist(UUID companyId, UUID opportunityId, UUID revisionId, Instant now) {
		return jdbc.queryForList("""
			INSERT INTO application_checklists (id, company_id, opportunity_id, checklist_status, started_at, is_active,
			    readiness_status, readiness_basis_json, lock_version, current_opportunity_revision_id, lifecycle_seq)
			VALUES (:id, :company, :opp, 'IN_PROGRESS', :now, true, 'NOT_VERIFIED', '{}'::jsonb, 0, :rev, 1)
			ON CONFLICT (company_id, opportunity_id) DO NOTHING
			RETURNING id
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("company", companyId)
			.addValue("opp", opportunityId).addValue("rev", revisionId).addValue("now", ts(now)), UUID.class).stream()
			.findFirst();
	}

	/**
	 * 준비 한 건과 하위 기록을 지운다(FK가 모두 RESTRICT라 하위부터, 기업 정리 {@code CompanyNoticeDataCleanup}과 같은 순서).
	 * 기업 마감 처리 상태는 이 준비 항목에 연결된 것만 지운다.
	 */
	void deleteChecklist(UUID checklistId) {
		MapSqlParameterSource p = new MapSqlParameterSource("checklist", checklistId);
		String items = "SELECT id FROM application_checklist_items WHERE application_checklist_id = :checklist";
		jdbc.update("DELETE FROM company_deadline_states WHERE application_checklist_item_id IN (" + items + ")", p);
		jdbc.update("DELETE FROM checklist_document_links WHERE application_checklist_item_id IN (" + items + ")", p);
		jdbc.update("DELETE FROM checklist_item_status_events WHERE application_checklist_item_id IN (" + items + ")", p);
		jdbc.update("DELETE FROM application_checklist_item_evidence WHERE application_checklist_item_id IN (" + items + ")", p);
		jdbc.update("DELETE FROM application_checklist_items WHERE application_checklist_id = :checklist", p);
		jdbc.update("DELETE FROM application_checklist_verifications WHERE application_checklist_id = :checklist", p);
		jdbc.update("DELETE FROM preparation_status_events WHERE application_checklist_id = :checklist", p);
		jdbc.update("DELETE FROM application_checklists WHERE id = :checklist", p);
	}

	Optional<UUID> findChecklistId(UUID companyId, UUID opportunityId) {
		return jdbc.queryForList("SELECT id FROM application_checklists WHERE company_id = :company AND opportunity_id = :opp",
			new MapSqlParameterSource().addValue("company", companyId).addValue("opp", opportunityId), UUID.class).stream()
			.findFirst();
	}

	Optional<Checklist> findChecklist(UUID companyId, UUID checklistId, boolean lock) {
		return jdbc.query(CHECKLIST_SELECT + " WHERE c.company_id = :company AND c.id = :id" + (lock ? " FOR UPDATE OF c" : ""),
			new MapSqlParameterSource().addValue("company", companyId).addValue("id", checklistId), this::checklist)
			.stream().findFirst();
	}

	List<Checklist> listChecklists(UUID companyId, String status) {
		return jdbc.query(CHECKLIST_SELECT + """
			 WHERE c.company_id = :company AND (CAST(:status AS text) IS NULL OR c.checklist_status = :status)
			ORDER BY c.is_active DESC, c.started_at DESC, c.id
			""", new MapSqlParameterSource().addValue("company", companyId).addValue("status", status), this::checklist);
	}

	List<Checklist> listChecklistsForChat(UUID companyId, int limit) {
		return jdbc.query(CHECKLIST_SELECT + """
			 WHERE c.company_id = :company
			 ORDER BY c.is_active DESC, c.started_at DESC, c.id
			 LIMIT :limit
			""", new MapSqlParameterSource().addValue("company", companyId).addValue("limit", limit), this::checklist);
	}

	private static final String CHECKLIST_SELECT = """
		SELECT c.id, c.company_id, c.opportunity_id, c.checklist_status, c.is_active, c.started_at, c.closed_at,
		       c.lock_version, c.lifecycle_seq, c.current_opportunity_revision_id, o.record_status, o.notice_no,
		       r.notice_title,
		       (SELECT e.changed_by_user_id FROM preparation_status_events e
		        WHERE e.application_checklist_id = c.id AND e.event_type = 'START' ORDER BY e.event_sequence LIMIT 1) AS started_by
		FROM application_checklists c
		JOIN opportunity o ON o.id = c.opportunity_id
		JOIN opportunity_revision r ON r.id = c.current_opportunity_revision_id
		""";

	private Checklist checklist(ResultSet rs, int n) throws SQLException {
		return new Checklist(rs.getObject("id", UUID.class), rs.getObject("company_id", UUID.class),
			rs.getObject("opportunity_id", UUID.class), rs.getString("checklist_status"), rs.getBoolean("is_active"),
			instant(rs, "started_at"), instant(rs, "closed_at"), rs.getLong("lock_version"), rs.getLong("lifecycle_seq"),
			rs.getObject("current_opportunity_revision_id", UUID.class), rs.getString("record_status"),
			rs.getString("notice_no"), rs.getString("notice_title"), rs.getObject("started_by", UUID.class));
	}

	/** 상태·활성·종료 시각·제출 확인 상태를 바꾸고 lock_version을 올린다. lifecycleBump면 lifecycle_seq도 올린다. */
	void updateChecklist(UUID id, String status, boolean active, Instant closedAt, String readiness, boolean lifecycleBump) {
		jdbc.update("""
			UPDATE application_checklists
			SET checklist_status = :status, is_active = :active, closed_at = :closedAt, readiness_status = :readiness,
			    lock_version = lock_version + 1, lifecycle_seq = lifecycle_seq + CASE WHEN :bump THEN 1 ELSE 0 END
			WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", id).addValue("status", status).addValue("active", active)
			.addValue("closedAt", ts(closedAt)).addValue("readiness", readiness).addValue("bump", lifecycleBump));
	}

	// ---- 준비 상태 이력(150) ----

	void insertPreparationEvent(UUID checklistId, String type, String before, String after, UUID userId, String reason,
		UUID revisionId, Instant now) {
		jdbc.update("""
			INSERT INTO preparation_status_events (id, application_checklist_id, event_sequence, event_type, before_status,
			    after_status, actor_type, changed_by_user_id, actor_ref, reason_code, opportunity_revision_id, idempotency_key,
			    occurred_at)
			SELECT :id, :checklist, COALESCE(MAX(event_sequence), 0) + 1, :type, :before, :after,
			       CASE WHEN CAST(:user AS uuid) IS NULL THEN 'SYSTEM' ELSE 'USER' END, :user,
			       COALESCE(CAST(:user AS text), 'notice-preparation'), :reason, :rev, :key, :now
			FROM preparation_status_events WHERE application_checklist_id = :checklist
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("checklist", checklistId)
			.addValue("type", type).addValue("before", before).addValue("after", after).addValue("user", userId)
			.addValue("reason", reason).addValue("rev", revisionId).addValue("key", type + ":" + IdGenerator.newId())
			.addValue("now", ts(now)));
	}

	// ---- 항목(108) ----

	/** 준비 시작 때 공고 제출 서류 요구(106)를 항목으로 복사한다. */
	int copySubmissionRequirements(UUID checklistId, UUID requirementRevisionId, UUID originRevisionId) {
		return jdbc.update("""
			INSERT INTO application_checklist_items (id, application_checklist_id, origin_opportunity_revision_id,
			    submission_requirement_id, item_key, item_type, title, description, is_required, due_at, completion_status,
			    validity_status, review_required, display_order, version_mapping_json, creation_source)
			SELECT gen_random_uuid(), :checklist, :origin, s.id, 'notice:' || s.item_id, 'SUBMISSION_DOCUMENT', s.title,
			       s.description, s.is_required, s.due_at, 'NOT_STARTED', 'VALID', false,
			       (ROW_NUMBER() OVER (ORDER BY s.item_id))::int - 1,
			       jsonb_build_object('submissionRequirementId', s.id::text, 'noticeVersionId', CAST(:reqRev AS text)), 'NOTICE'
			FROM submission_requirements s WHERE """ + SubmissionRequirementSource.USABLE,
			new MapSqlParameterSource().addValue("checklist", checklistId).addValue("reqRev", requirementRevisionId)
			.addValue("origin", originRevisionId));
	}

	/** PRE-002 기본 제출 서류({@link DefaultChecklistItems}). 필수 공고 항목, 106 연결 없음, 화면 순서대로. */
	void insertDefaultItems(UUID checklistId, UUID originRevisionId) {
		int order = 0;
		for (DefaultChecklistItems.Item item : DefaultChecklistItems.ITEMS) {
			jdbc.update("""
				INSERT INTO application_checklist_items (id, application_checklist_id, origin_opportunity_revision_id,
				    submission_requirement_id, item_key, item_type, title, description, is_required, due_at, completion_status,
				    validity_status, review_required, display_order, version_mapping_json, creation_source)
				VALUES (:id, :checklist, :origin, NULL, :key, 'SUBMISSION_DOCUMENT', :title, :description, true, NULL,
				        'NOT_STARTED', 'VALID', false, :order, jsonb_build_object('defaultSet', CAST(:set AS text)), 'NOTICE')
				""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("checklist", checklistId)
				.addValue("origin", originRevisionId).addValue("key", item.key()).addValue("title", item.title())
				.addValue("description", DefaultChecklistItems.DESCRIPTION).addValue("order", order++)
				.addValue("set", DefaultChecklistItems.SET_VERSION));
		}
	}

	/** 준비가 따르는 공고 버전(단위면 부모 버전)의 제출 서류 출처 상태({@link SubmissionRequirementSource#status}). */
	String requirementSource(UUID currentRevisionId) {
		UUID requirementRevision = jdbc.queryForObject("""
			SELECT COALESCE(parent_opportunity_revision_id, id) FROM opportunity_revision WHERE id = :rev
			""", new MapSqlParameterSource("rev", currentRevisionId), UUID.class);
		return SubmissionRequirementSource.status(jdbc, requirementRevision);
	}

	List<ItemRow> items(UUID checklistId) {
		return jdbc.query(ITEM_SELECT + " WHERE i.application_checklist_id = :checklist AND i.deleted_at IS NULL"
			+ " ORDER BY i.display_order, i.created_at, i.id", new MapSqlParameterSource("checklist", checklistId), this::item);
	}

	Optional<ItemRow> lockItem(UUID checklistId, UUID itemId) {
		return jdbc.query(ITEM_SELECT + " WHERE i.application_checklist_id = :checklist AND i.id = :id AND i.deleted_at IS NULL"
			+ " FOR UPDATE", new MapSqlParameterSource().addValue("checklist", checklistId).addValue("id", itemId), this::item)
			.stream().findFirst();
	}

	private static final String ITEM_SELECT = """
		SELECT i.id, i.item_key, i.item_type, i.title, i.description, i.is_required, i.due_at, i.completion_status,
		       i.review_required, i.creation_source, i.submission_requirement_id, i.display_order, i.lock_version,
		       i.origin_opportunity_revision_id, i.assignee_user_id,
		       (SELECT sr.required_condition FROM submission_requirements sr WHERE sr.id = i.submission_requirement_id)
		           AS required_condition,
		       (SELECT sr.requiredness FROM submission_requirements sr WHERE sr.id = i.submission_requirement_id)
		           AS requiredness
		FROM application_checklist_items i
		""";

	private ItemRow item(ResultSet rs, int n) throws SQLException {
		return new ItemRow(rs.getObject("id", UUID.class), rs.getString("item_key"), rs.getString("item_type"),
			rs.getString("title"), rs.getString("description"), rs.getBoolean("is_required"), instant(rs, "due_at"),
			rs.getString("completion_status"), rs.getBoolean("review_required"), rs.getString("creation_source"),
			rs.getObject("submission_requirement_id", UUID.class), rs.getInt("display_order"), rs.getLong("lock_version"),
			rs.getObject("origin_opportunity_revision_id", UUID.class), rs.getObject("assignee_user_id", UUID.class),
			rs.getString("required_condition"), rs.getString("requiredness"));
	}

	/** 담당자 지정·해제(null). */
	void updateItemAssignee(UUID itemId, UUID assigneeUserId) {
		jdbc.update("""
			UPDATE application_checklist_items SET assignee_user_id = :assignee, lock_version = lock_version + 1 WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", itemId).addValue("assignee", assigneeUserId));
	}

	/** 그 기업 준비에서 이 사용자가 담당인 삭제되지 않은 항목(중단된 준비 제외). */
	List<AssignedRow> assignedItems(UUID companyId, UUID userId) {
		return jdbc.query("""
			SELECT c.id AS checklist_id, c.checklist_status, r.notice_title, i.id, i.item_key, i.item_type, i.title,
			       i.description, i.is_required, i.due_at, i.completion_status, i.review_required, i.creation_source,
			       i.submission_requirement_id, i.display_order, i.lock_version, i.origin_opportunity_revision_id,
			       i.assignee_user_id,
			       (SELECT sr.required_condition FROM submission_requirements sr WHERE sr.id = i.submission_requirement_id)
			           AS required_condition,
			       (SELECT sr.requiredness FROM submission_requirements sr WHERE sr.id = i.submission_requirement_id)
			           AS requiredness
			FROM application_checklist_items i
			JOIN application_checklists c ON c.id = i.application_checklist_id
			JOIN opportunity_revision r ON r.id = c.current_opportunity_revision_id
			WHERE c.company_id = :company AND i.assignee_user_id = :user AND i.deleted_at IS NULL
			  AND c.checklist_status <> 'STOPPED'
			ORDER BY i.due_at NULLS LAST, c.started_at, i.display_order, i.id
			""", new MapSqlParameterSource().addValue("company", companyId).addValue("user", userId),
			(rs, n) -> new AssignedRow(rs.getObject("checklist_id", UUID.class), rs.getString("checklist_status"),
				rs.getString("notice_title"), item(rs, n)));
	}

	void insertSystemItemEvent(UUID itemId, String before, String after, String reason, Instant now) {
		jdbc.update("""
			INSERT INTO checklist_item_status_events (id, application_checklist_item_id, changed_by_user_id, before_status,
			    after_status, changed_at, change_reason, idempotency_key, actor_type, actor_ref)
			VALUES (:id, :item, NULL, :before, :after, :now, :reason, :key, 'SYSTEM', 'notice-preparation')
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("item", itemId)
			.addValue("before", before).addValue("after", after).addValue("now", ts(now)).addValue("reason", reason)
			.addValue("key", reason + ":" + IdGenerator.newId()));
	}

	UUID insertUserItem(UUID checklistId, UUID originRevisionId, String title, String description, boolean required,
		String itemType, Instant dueAt, UUID userId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO application_checklist_items (id, application_checklist_id, origin_opportunity_revision_id, item_key,
			    item_type, title, description, is_required, due_at, completion_status, validity_status, review_required,
			    display_order, version_mapping_json, creation_source, created_by_user_id)
			SELECT :id, :checklist, :origin, 'user:' || CAST(:id AS text), :type, :title, :description, :required, :due,
			       'NOT_STARTED', 'VALID', false, COALESCE(MAX(display_order), -1) + 1, '{}'::jsonb, 'USER', :user
			FROM application_checklist_items WHERE application_checklist_id = :checklist
			""", new MapSqlParameterSource().addValue("id", id).addValue("checklist", checklistId)
			.addValue("origin", originRevisionId).addValue("type", itemType).addValue("title", title)
			.addValue("description", description).addValue("required", required).addValue("due", ts(dueAt))
			.addValue("user", userId));
		return id;
	}

	void updateItemCheck(UUID itemId, boolean checked, boolean clearReview, Instant now) {
		jdbc.update("""
			UPDATE application_checklist_items
			SET completion_status = CASE WHEN :checked THEN 'DONE' ELSE 'NOT_STARTED' END,
			    completed_at = CASE WHEN :checked THEN CAST(:now AS timestamptz) END,
			    review_required = CASE WHEN :clear THEN false ELSE review_required END,
			    lock_version = lock_version + 1
			WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", itemId).addValue("checked", checked)
			.addValue("clear", clearReview).addValue("now", ts(now)));
	}

	/** 기본 항목 해당 없음 표시·해제(체크 해제 상태로 되돌림). */
	void updateItemNotApplicable(UUID itemId, boolean notApplicable) {
		jdbc.update("""
			UPDATE application_checklist_items
			SET completion_status = CASE WHEN :na THEN 'NOT_APPLICABLE' ELSE 'NOT_STARTED' END, completed_at = NULL,
			    lock_version = lock_version + 1
			WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", itemId).addValue("na", notApplicable));
	}

	void updateItemContent(UUID itemId, String title, String description, boolean required, Instant dueAt) {
		jdbc.update("""
			UPDATE application_checklist_items
			SET title = :title, description = :description, is_required = :required, due_at = :due,
			    lock_version = lock_version + 1
			WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", itemId).addValue("title", title)
			.addValue("description", description).addValue("required", required).addValue("due", ts(dueAt)));
	}

	void softDeleteItem(UUID itemId, Instant now) {
		jdbc.update("""
			UPDATE application_checklist_items
			SET deleted_at = :now, deletion_reason = 'USER_DELETED', lock_version = lock_version + 1
			WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", itemId).addValue("now", ts(now)));
	}

	void insertItemEvent(UUID itemId, String before, String after, UUID userId, String reason, Instant now) {
		jdbc.update("""
			INSERT INTO checklist_item_status_events (id, application_checklist_item_id, changed_by_user_id, before_status,
			    after_status, changed_at, change_reason, idempotency_key, actor_type, actor_ref)
			VALUES (:id, :item, :user, :before, :after, :now, :reason, :key, 'USER', CAST(:user AS text))
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("item", itemId)
			.addValue("user", userId).addValue("before", before).addValue("after", after).addValue("now", ts(now))
			.addValue("reason", reason).addValue("key", reason + ":" + IdGenerator.newId()));
	}

	// ---- 제출 확인(143) ----

	Optional<VerificationRow> latestVerification(UUID checklistId) {
		return jdbc.query(VERIFICATION_SELECT + " WHERE application_checklist_id = :checklist"
			+ " ORDER BY verification_sequence DESC LIMIT 1", new MapSqlParameterSource("checklist", checklistId),
			this::verification).stream().findFirst();
	}

	Optional<VerificationRow> findVerification(UUID checklistId, String idempotencyKey) {
		return jdbc.query(VERIFICATION_SELECT + " WHERE application_checklist_id = :checklist AND idempotency_key = :key",
			new MapSqlParameterSource().addValue("checklist", checklistId).addValue("key", idempotencyKey),
			this::verification).stream().findFirst();
	}

	private static final String VERIFICATION_SELECT = """
		SELECT id, opportunity_revision_id, verified_by_user_id, verified_at, no_required_items_confirmed, required_item_count,
		       item_set_hash, hash_schema_version, verification_sequence
		FROM application_checklist_verifications
		""";

	private VerificationRow verification(ResultSet rs, int n) throws SQLException {
		return new VerificationRow(rs.getObject("id", UUID.class), rs.getObject("opportunity_revision_id", UUID.class),
			rs.getObject("verified_by_user_id", UUID.class), instant(rs, "verified_at"),
			rs.getBoolean("no_required_items_confirmed"), rs.getInt("required_item_count"), rs.getString("item_set_hash"),
			rs.getString("hash_schema_version"));
	}

	void insertVerification(UUID checklistId, UUID revisionId, UUID userId, Instant now, boolean noRequired,
		int requiredCount, String hash, String idempotencyKey, String schemaVersion) {
		jdbc.update("""
			INSERT INTO application_checklist_verifications (id, application_checklist_id, opportunity_revision_id,
			    verified_by_user_id, verified_at, no_required_items_confirmed, required_item_count, item_set_hash,
			    idempotency_key, hash_schema_version, verification_sequence)
			SELECT :id, :checklist, :rev, :user, :now, :noRequired, :count, :hash, :key, :schema,
			       COALESCE(MAX(verification_sequence), 0) + 1
			FROM application_checklist_verifications WHERE application_checklist_id = :checklist
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("checklist", checklistId)
			.addValue("rev", revisionId).addValue("user", userId).addValue("now", ts(now)).addValue("noRequired", noRequired)
			.addValue("count", requiredCount).addValue("hash", hash).addValue("key", idempotencyKey)
			.addValue("schema", schemaVersion));
	}

	// ---- 보관 자료 연결 ----

	List<LinkRow> links(UUID checklistId) {
		return jdbc.query("""
			SELECT l.application_checklist_item_id, l.company_document_id, l.link_status,
			       COALESCE(l.confirmed_at, l.proposed_at, l.created_at) AS linked_at
			FROM checklist_document_links l JOIN application_checklist_items i ON i.id = l.application_checklist_item_id
			WHERE i.application_checklist_id = :checklist AND l.link_status IN ('PROPOSED', 'CONFIRMED')
			ORDER BY linked_at, l.id
			""", new MapSqlParameterSource("checklist", checklistId), (rs, n) -> new LinkRow(
			rs.getObject("application_checklist_item_id", UUID.class), rs.getObject("company_document_id", UUID.class),
			rs.getString("link_status"), instant(rs, "linked_at")));
	}

	/** 그 기업의 삭제되지 않은 문서인지. */
	boolean companyDocumentUsable(UUID companyId, UUID documentId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM company_documents
			               WHERE id = :doc AND company_id = :company AND document_status <> 'DELETED')
			""", new MapSqlParameterSource().addValue("doc", documentId).addValue("company", companyId), Boolean.class));
	}

	/** 살아 있는 연결이 있으면 CONFIRMED로 올리고, 없으면 새 CONFIRMED 연결을 만든다. @return 새로 연결했거나 확정했으면 true */
	boolean confirmLink(UUID itemId, UUID documentId, UUID userId, Instant now) {
		int updated = jdbc.update("""
			UPDATE checklist_document_links SET link_status = 'CONFIRMED', confirmed_by_user_id = :user, confirmed_at = :now
			WHERE application_checklist_item_id = :item AND company_document_id = :doc AND link_status = 'PROPOSED'
			""", new MapSqlParameterSource().addValue("item", itemId).addValue("doc", documentId).addValue("user", userId)
			.addValue("now", ts(now)));
		if (updated > 0) {
			return true;
		}
		return jdbc.update("""
			INSERT INTO checklist_document_links (id, application_checklist_item_id, company_document_id, confirmed_by_user_id,
			    match_reason, link_status, confirmed_at)
			VALUES (:id, :item, :doc, :user, 'MANUAL', 'CONFIRMED', :now)
			ON CONFLICT (application_checklist_item_id, company_document_id) WHERE link_status IN ('PROPOSED', 'CONFIRMED')
			DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("item", itemId)
			.addValue("doc", documentId).addValue("user", userId).addValue("now", ts(now))) > 0;
	}

	/** 확정 연결은 RELEASED, 제안(PROPOSED)은 REJECTED로 남긴다(같은 문서를 다시 제안하지 않음, PRE-003B). */
	int releaseLink(UUID itemId, UUID documentId, Instant now) {
		return jdbc.update("""
			UPDATE checklist_document_links
			SET link_status = CASE link_status WHEN 'PROPOSED' THEN 'REJECTED' ELSE 'RELEASED' END, released_at = :now
			WHERE application_checklist_item_id = :item AND company_document_id = :doc AND link_status IN ('PROPOSED', 'CONFIRMED')
			""", new MapSqlParameterSource().addValue("item", itemId).addValue("doc", documentId).addValue("now", ts(now)));
	}

	// ---- PRE-003B 자동 연결 제안 ----

	/** 제안 대상 기업 문서(삭제 제외). 이름은 표시 이름 우선. */
	List<DocumentSuggestionMatcher.Document> suggestableDocuments(UUID companyId) {
		return jdbc.query("""
			SELECT id, COALESCE(NULLIF(btrim(display_name), ''), original_name) AS name, document_type, uploaded_at
			FROM company_documents WHERE company_id = :company AND document_status <> 'DELETED'
			ORDER BY uploaded_at DESC, id
			""", new MapSqlParameterSource("company", companyId), (rs, n) -> new DocumentSuggestionMatcher.Document(
			rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("document_type"), instant(rs, "uploaded_at")));
	}

	/** 항목에 이미 제안·확정·거절된 문서(다시 제안하지 않음). 해제(RELEASED)된 문서는 다시 제안할 수 있다. */
	java.util.Set<UUID> notSuggestableDocuments(UUID itemId) {
		return new java.util.HashSet<>(jdbc.queryForList("""
			SELECT company_document_id FROM checklist_document_links
			WHERE application_checklist_item_id = :item AND link_status IN ('PROPOSED', 'CONFIRMED', 'REJECTED')
			""", new MapSqlParameterSource("item", itemId), UUID.class));
	}

	boolean insertProposal(UUID itemId, UUID documentId, java.math.BigDecimal score, String reason, Instant now) {
		return jdbc.update("""
			INSERT INTO checklist_document_links (id, application_checklist_item_id, company_document_id, match_reason,
			    match_score, rules_version, link_status, proposed_at)
			VALUES (:id, :item, :doc, :reason, :score, :rules, 'PROPOSED', :now)
			ON CONFLICT (application_checklist_item_id, company_document_id) WHERE link_status IN ('PROPOSED', 'CONFIRMED')
			DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("item", itemId)
			.addValue("doc", documentId).addValue("reason", reason).addValue("score", score)
			.addValue("rules", DocumentSuggestionMatcher.RULES_VERSION).addValue("now", ts(now))) > 0;
	}

	// ---- 개인 저장 자동 등록(7.3) ----

	void saveForUserIfAbsent(UUID companyId, UUID userId, UUID announcementId, Instant now) {
		jdbc.update("""
			INSERT INTO saved_opportunities (id, company_id, saved_by_user_id, opportunity_id, saved_at, is_active, is_test_data)
			VALUES (:id, :company, :user, :opp, :now, true, false)
			ON CONFLICT (company_id, saved_by_user_id, opportunity_id) WHERE is_active DO NOTHING
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("company", companyId)
			.addValue("user", userId).addValue("opp", announcementId).addValue("now", ts(now)));
	}

	// ---- 도우미 ----

	private static Timestamp ts(Instant instant) {
		return instant == null ? null : Timestamp.from(instant);
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		Timestamp t = rs.getTimestamp(column);
		return t == null ? null : t.toInstant();
	}

	record Opportunity(UUID id, String unitType, String recordStatus, UUID currentRevisionId) {

		boolean cancelled() {
			return "CANCELLED".equals(recordStatus);
		}
	}

	record Checklist(UUID id, UUID companyId, UUID opportunityId, String status, boolean active, Instant startedAt,
					 Instant closedAt, long lockVersion, long lifecycleSeq, UUID currentRevisionId, String recordStatus,
					 String noticeNo, String title, UUID startedBy) {
	}

	record ItemRow(UUID id, String itemKey, String itemType, String title, String description, boolean required,
				   Instant dueAt, String completionStatus, boolean reviewRequired, String creationSource,
				   UUID submissionRequirementId, int displayOrder, long lockVersion, UUID originRevisionId,
				   UUID assigneeUserId, String requiredCondition, String requiredness) {

		boolean userCreated() {
			return "USER".equals(creationSource);
		}

		/** 4.8 항목 상태. */
		String status() {
			return reviewRequired ? "RECONFIRMATION_REQUIRED" : "DONE".equals(completionStatus) ? "CHECKED" : "UNCHECKED";
		}

		/** 재확인 전에는 체크해도 완료로 세지 않는다(7.6). */
		boolean done() {
			return !reviewRequired && "DONE".equals(completionStatus);
		}

		/** PRE-002 기본 항목을 사용자가 "해당 없음"으로 표시함(completion_status NOT_APPLICABLE). */
		boolean notApplicable() {
			return "NOT_APPLICABLE".equals(completionStatus);
		}

		/** 필수 개수·완료 판단·제출 확인 해시에 쓰는 필수 여부: 필수이면서 해당 없음이 아닌 것. */
		boolean countsAsRequired() {
			return required && !notApplicable();
		}
	}

	record VerificationRow(UUID id, UUID revisionId, UUID verifiedBy, Instant verifiedAt, boolean noRequired,
						   int requiredCount, String hash, String schemaVersion) {
	}

	record LinkRow(UUID itemId, UUID documentId, String linkStatus, Instant linkedAt) {
	}

	record AssignedRow(UUID checklistId, String checklistStatus, String noticeTitle, ItemRow item) {
	}
}
