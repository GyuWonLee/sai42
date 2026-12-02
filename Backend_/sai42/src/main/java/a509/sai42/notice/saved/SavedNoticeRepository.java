package a509.sai42.notice.saved;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.common.entity.IdGenerator;

/**
 * 개인 저장 공고(ERD 120 saved_opportunities)와 저장·준비 상태 조회에 필요한 공고·준비(002·003·107) 읽기.
 */
@Repository
class SavedNoticeRepository {

	private final NamedParameterJdbcTemplate jdbc;

	SavedNoticeRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** 공고 공개 상태. ANNOUNCEMENT가 아니거나 없으면 empty. */
	Optional<NoticeAvailability> findAnnouncement(UUID noticeId) {
		return jdbc.query("""
			SELECT o.id, EXISTS (SELECT 1 FROM opportunity_revision r
			                     WHERE r.opportunity_id = o.id AND r.revision_status = 'FINALIZED') AS finalized
			FROM opportunity o WHERE o.id = :id AND o.unit_type = 'ANNOUNCEMENT'
			""", new MapSqlParameterSource("id", noticeId),
			(rs, i) -> new NoticeAvailability(rs.getObject("id", UUID.class), rs.getBoolean("finalized"))).stream()
			.findFirst();
	}

	/**
	 * 활성 저장이 없을 때만 새 행을 넣는다(부분 UNIQUE {@code uqx_saved_opportunities_active} 위 ON CONFLICT). 동시 저장이 겹쳐도
	 * 활성 행은 하나이고, 이미 있으면 empty를 돌려준다.
	 */
	Optional<SavedRow> insertIfAbsent(UUID companyId, UUID userId, UUID noticeId, Instant now) {
		return jdbc.query("""
			INSERT INTO saved_opportunities (id, company_id, saved_by_user_id, opportunity_id, saved_at, released_at,
			                                 is_active, is_test_data)
			VALUES (:id, :company, :user, :notice, :now, NULL, true, false)
			ON CONFLICT (company_id, saved_by_user_id, opportunity_id) WHERE is_active DO NOTHING
			RETURNING id, company_id, opportunity_id, saved_at
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("company", companyId)
			.addValue("user", userId).addValue("notice", noticeId).addValue("now", Timestamp.from(now)),
			SavedNoticeRepository::savedRow).stream().findFirst();
	}

	/** 사용자의 이 공고 활성 저장(기업 문맥별). {@code lock}이면 해제 경합을 막기 위해 행을 잠근다. */
	List<SavedRow> findActive(UUID userId, UUID noticeId, UUID companyId, boolean lock) {
		return jdbc.query("""
			SELECT id, company_id, opportunity_id, saved_at FROM saved_opportunities
			WHERE saved_by_user_id = :user AND opportunity_id = :notice AND is_active
			  AND (CAST(:company AS uuid) IS NULL OR company_id = CAST(:company AS uuid))
			ORDER BY saved_at, id
			""" + (lock ? " FOR UPDATE" : ""), new MapSqlParameterSource().addValue("user", userId)
			.addValue("notice", noticeId).addValue("company", companyId), SavedNoticeRepository::savedRow);
	}

	/** 활성 저장 해제(is_active=false, released_at 기록). 이미 해제됐으면 0. */
	int release(UUID savedId, UUID userId, Instant now) {
		return jdbc.update("""
			UPDATE saved_opportunities SET is_active = false, released_at = :now
			WHERE id = :id AND saved_by_user_id = :user AND is_active
			""", new MapSqlParameterSource().addValue("id", savedId).addValue("user", userId)
			.addValue("now", Timestamp.from(now)));
	}

	/**
	 * 본인 활성 저장 목록(테스트 데이터 제외) — saved_at 내림차순, id 내림차순 키셋. 현재 공개 정보(최신 FINALIZED ANNOUNCEMENT 버전)를
	 * 함께 읽고, 공개 버전이 없으면 공고 정보는 NULL이다. 기업 데이터(준비·메모·추천 등)는 읽지 않는다.
	 */
	List<ListRow> findList(UUID userId, Instant afterSavedAt, UUID afterId, int limit) {
		return jdbc.query("""
			SELECT s.id, s.company_id, s.opportunity_id, s.saved_at, o.notice_no, o.record_status, v.notice_title,
			       v.id AS revision_id
			FROM saved_opportunities s
			JOIN opportunity o ON o.id = s.opportunity_id
			LEFT JOIN LATERAL (SELECT r.id, r.notice_title FROM opportunity_revision r
			                   WHERE r.opportunity_id = o.id AND r.revision_status = 'FINALIZED'
			                     AND o.unit_type = 'ANNOUNCEMENT'
			                   ORDER BY r.revision_no DESC LIMIT 1) v ON true
			WHERE s.saved_by_user_id = :user AND s.is_active AND NOT s.is_test_data
			  AND (CAST(:afterAt AS timestamptz) IS NULL
			       OR (s.saved_at, s.id) < (CAST(:afterAt AS timestamptz), CAST(:afterId AS uuid)))
			ORDER BY s.saved_at DESC, s.id DESC
			LIMIT :limit
			""", new MapSqlParameterSource().addValue("user", userId)
			.addValue("afterAt", afterSavedAt == null ? null : Timestamp.from(afterSavedAt)).addValue("afterId", afterId)
			.addValue("limit", limit), (rs, i) -> new ListRow(rs.getObject("id", UUID.class),
			rs.getObject("company_id", UUID.class), rs.getObject("opportunity_id", UUID.class),
			rs.getTimestamp("saved_at").toInstant(), rs.getString("notice_no"), rs.getString("record_status"),
			rs.getObject("revision_id", UUID.class), rs.getString("notice_title")));
	}

	/**
	 * 기업의 이 공고 관련 준비(107) — 공고 자체 또는 이 공고에 연결된 신청 단위(신청 단위 버전의 parent가 이 공고 버전)의 준비.
	 * 활성 준비가 먼저, 그다음 시작 시각 순.
	 */
	List<PreparationRow> findPreparations(UUID companyId, UUID noticeId) {
		return jdbc.query("""
			SELECT c.id, c.opportunity_id, c.checklist_status, c.is_active
			FROM application_checklists c
			WHERE c.company_id = :company
			  AND (c.opportunity_id = :notice
			       OR c.opportunity_id IN (SELECT r.opportunity_id FROM opportunity_revision r
			                               JOIN opportunity_revision p ON p.id = r.parent_opportunity_revision_id
			                               WHERE p.opportunity_id = :notice))
			ORDER BY c.is_active DESC, c.started_at, c.id
			""", new MapSqlParameterSource().addValue("company", companyId).addValue("notice", noticeId),
			(rs, i) -> new PreparationRow(rs.getObject("id", UUID.class), rs.getObject("opportunity_id", UUID.class),
				rs.getString("checklist_status"), rs.getBoolean("is_active")));
	}

	private static SavedRow savedRow(ResultSet rs, int i) throws SQLException {
		return new SavedRow(rs.getObject("id", UUID.class), rs.getObject("company_id", UUID.class),
			rs.getObject("opportunity_id", UUID.class), rs.getTimestamp("saved_at").toInstant());
	}

	record NoticeAvailability(UUID noticeId, boolean finalized) {
	}

	record SavedRow(UUID id, UUID companyId, UUID noticeId, Instant savedAt) {
	}

	record ListRow(UUID id, UUID companyId, UUID noticeId, Instant savedAt, String noticeNo, String recordStatus,
				   UUID currentVersionId, String title) {
	}

	record PreparationRow(UUID id, UUID opportunityId, String status, boolean active) {
	}
}
