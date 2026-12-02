package a509.sai42.notice.preparation;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.preparation.PreparationRepository.ItemRow;

/**
 * 공고 정정 시 준비 체크리스트를 새 공고 버전으로 맞춘다(API 15.6).
 *
 * <ul>
 *   <li><b>언제</b>: 새 공고 버전이 FINALIZED 되는 트랜잭션(진행 중·완료 준비) 또는 중단된 준비를 재개할 때.</li>
 *   <li><b>항목 비교</b>: 공고 제출 서류 요구(106)를 항목 키({@code notice:<item_id>})로 새 버전과 비교한다.
 *       <ul>
 *         <li>제목·설명·필수·기한이 바뀐 항목 → 새 내용으로 고치고 RECONFIRMATION_REQUIRED(이력 보존, 체크 유지).</li>
 *         <li>같은 항목 → 그대로(체크 유지, 요구 행만 새 버전으로 연결).</li>
 *         <li>새 요구 → 항목 추가(UNCHECKED).</li>
 *         <li>사라진 요구 → 삭제하지 않고 RECONFIRMATION_REQUIRED(validity OBSOLETE).</li>
 *       </ul></li>
 *   <li><b>준비</b>: 현재 공고 버전을 새 버전으로 바꾼다. 제출 확인은 버전이 달라 자동으로 무효(RECONFIRMATION_REQUIRED)이고,
 *       COMPLETED였으면 IN_PROGRESS로 되돌린다(이력 REOPEN, SYSTEM).</li>
 *   <li>직접 추가한 항목(USER)은 건드리지 않는다. 같은 버전이면 아무것도 하지 않는다(멱등).</li>
 * </ul>
 */
@Component
public class PreparationRevisionSync {

	static final String ACTOR = "notice-preparation";

	private final NamedParameterJdbcTemplate jdbc;
	private final PreparationRepository repository;

	PreparationRevisionSync(NamedParameterJdbcTemplate jdbc, PreparationRepository repository) {
		this.jdbc = jdbc;
		this.repository = repository;
	}

	/**
	 * 새 공고 버전 최종화 트랜잭션에서 부른다. 이 공고·신청 단위를 대상으로 하는 진행 중·완료 준비를 최신 공개 버전으로 맞춘다
	 * (중단된 준비는 재개 때 맞춘다).
	 *
	 * @return 맞춘 준비 수
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public int syncActive(List<UUID> opportunityIds, Instant now) {
		if (opportunityIds.isEmpty()) {
			return 0;
		}
		List<UUID> checklists = jdbc.queryForList("""
			SELECT id FROM application_checklists
			WHERE opportunity_id IN (:ids) AND checklist_status <> 'STOPPED'
			ORDER BY id FOR UPDATE
			""", new MapSqlParameterSource("ids", opportunityIds), UUID.class);
		int synced = 0;
		for (UUID checklist : checklists) {
			if (sync(checklist, now)) {
				synced++;
			}
		}
		return synced;
	}

	/**
	 * 준비 하나를 대상 공고의 최신 공개 버전으로 맞춘다. 호출자가 준비 행을 잠갔어야 한다.
	 *
	 * @return 버전을 옮겼으면 true
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean sync(UUID checklistId, Instant now) {
		Map<String, Object> c = jdbc.queryForMap("""
			SELECT c.opportunity_id, c.current_opportunity_revision_id, c.checklist_status,
			       (SELECT r.id FROM opportunity_revision r WHERE r.opportunity_id = c.opportunity_id
			          AND r.revision_status = 'FINALIZED' ORDER BY r.revision_no DESC LIMIT 1) AS latest
			FROM application_checklists c WHERE c.id = :id
			""", new MapSqlParameterSource("id", checklistId));
		UUID current = (UUID) c.get("current_opportunity_revision_id");
		UUID latest = (UUID) c.get("latest");
		if (latest == null || latest.equals(current)) {
			return false;
		}
		UUID requirementRevision = jdbc.queryForList("""
			SELECT COALESCE(parent_opportunity_revision_id, id) FROM opportunity_revision WHERE id = :rev
			""", new MapSqlParameterSource("rev", latest), UUID.class).getFirst();
		reconcileItems(checklistId, requirementRevision, latest, now);
		String status = (String) c.get("checklist_status");
		boolean verified = Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM application_checklist_verifications WHERE application_checklist_id = :id)
			""", new MapSqlParameterSource("id", checklistId), Boolean.class));
		String next = "COMPLETED".equals(status) ? "IN_PROGRESS" : status;
		jdbc.update("""
			UPDATE application_checklists
			SET current_opportunity_revision_id = :rev, checklist_status = :status, readiness_status = :readiness,
			    lock_version = lock_version + 1
			WHERE id = :id
			""", new MapSqlParameterSource().addValue("id", checklistId).addValue("rev", latest).addValue("status", next)
			.addValue("readiness", verified ? "RECONFIRMATION_REQUIRED" : "NOT_VERIFIED"));
		if (!next.equals(status)) {
			repository.insertPreparationEvent(checklistId, "REOPEN", status, next, null, "NOTICE_VERSION_CHANGED", latest,
				now);
		}
		return true;
	}

	private void reconcileItems(UUID checklistId, UUID requirementRevision, UUID latest, Instant now) {
		Map<String, ItemRow> noticeItems = repository.items(checklistId).stream()
			.filter(i -> !i.userCreated() && i.itemKey().startsWith("notice:"))
			.collect(Collectors.toMap(ItemRow::itemKey, Function.identity(), (a, b) -> a));
		List<Requirement> requirements = jdbc.query("""
			SELECT s.id, s.item_id, s.title, s.description, s.is_required, s.due_at FROM submission_requirements s
			WHERE """ + SubmissionRequirementSource.USABLE + " ORDER BY s.item_id",
			new MapSqlParameterSource("reqRev", requirementRevision), (rs, n) -> new Requirement(
			rs.getObject("id", UUID.class), "notice:" + rs.getString("item_id"), rs.getString("title"),
			rs.getString("description"), rs.getBoolean("is_required"),
			Optional.ofNullable(rs.getTimestamp("due_at")).map(Timestamp::toInstant).orElse(null)));
		Set<String> seen = new HashSet<>();
		for (Requirement req : requirements) {
			seen.add(req.key());
			ItemRow item = noticeItems.get(req.key());
			if (item == null) {
				insertItem(checklistId, req, latest, requirementRevision);
			} else if (changed(item, req)) {
				jdbc.update("""
					UPDATE application_checklist_items
					SET title = :title, description = :description, is_required = :required, due_at = :due,
					    submission_requirement_id = :req, review_required = true, validity_status = 'MODIFIED',
					    lock_version = lock_version + 1
					WHERE id = :id
					""", new MapSqlParameterSource().addValue("id", item.id()).addValue("title", req.title())
					.addValue("description", req.description()).addValue("required", req.required())
					.addValue("due", req.dueAt() == null ? null : Timestamp.from(req.dueAt())).addValue("req", req.id()));
				event(item, now);
			} else {
				jdbc.update("UPDATE application_checklist_items SET submission_requirement_id = :req WHERE id = :id",
					new MapSqlParameterSource().addValue("id", item.id()).addValue("req", req.id()));
			}
		}
		// PRE-002 기본 항목: 실제 공고 제출 서류가 생기면 지우지 않고 재확인 필요로 돌린다(체크 이력 보존)
		if (!requirements.isEmpty()) {
			repository.items(checklistId).stream()
				.filter(i -> DefaultChecklistItems.isDefault(i.itemKey()) && !i.reviewRequired())
				.forEach(item -> {
					jdbc.update("""
						UPDATE application_checklist_items
						SET review_required = true, validity_status = 'OBSOLETE', lock_version = lock_version + 1
						WHERE id = :id
						""", new MapSqlParameterSource("id", item.id()));
					event(item, now);
				});
		}
		for (ItemRow item : noticeItems.values()) {
			if (!seen.contains(item.itemKey()) && !item.reviewRequired()) {
				jdbc.update("""
					UPDATE application_checklist_items
					SET review_required = true, validity_status = 'OBSOLETE', lock_version = lock_version + 1
					WHERE id = :id
					""", new MapSqlParameterSource("id", item.id()));
				event(item, now);
			}
		}
	}

	private void insertItem(UUID checklistId, Requirement req, UUID latest, UUID requirementRevision) {
		jdbc.update("""
			INSERT INTO application_checklist_items (id, application_checklist_id, origin_opportunity_revision_id,
			    submission_requirement_id, item_key, item_type, title, description, is_required, due_at, completion_status,
			    validity_status, review_required, display_order, version_mapping_json, creation_source)
			SELECT gen_random_uuid(), :checklist, :origin, :req, :key, 'SUBMISSION_DOCUMENT', :title, :description, :required,
			       :due, 'NOT_STARTED', 'VALID', false, COALESCE(MAX(display_order), -1) + 1,
			       jsonb_build_object('submissionRequirementId', CAST(:req AS text), 'noticeVersionId', CAST(:reqRev AS text)),
			       'NOTICE'
			FROM application_checklist_items WHERE application_checklist_id = :checklist
			""", new MapSqlParameterSource().addValue("checklist", checklistId).addValue("origin", latest)
			.addValue("req", req.id()).addValue("key", req.key()).addValue("title", req.title())
			.addValue("description", req.description()).addValue("required", req.required())
			.addValue("due", req.dueAt() == null ? null : Timestamp.from(req.dueAt())).addValue("reqRev", requirementRevision));
	}

	private void event(ItemRow item, Instant now) {
		repository.insertSystemItemEvent(item.id(), item.status(), "RECONFIRMATION_REQUIRED", "NOTICE_VERSION_CHANGED", now);
	}

	private static boolean changed(ItemRow item, Requirement req) {
		return !Objects.equals(item.title(), req.title()) || !Objects.equals(item.description(), req.description())
			|| item.required() != req.required() || !Objects.equals(item.dueAt(), req.dueAt());
	}

	private record Requirement(UUID id, String key, String title, String description, boolean required, Instant dueAt) {
	}
}
