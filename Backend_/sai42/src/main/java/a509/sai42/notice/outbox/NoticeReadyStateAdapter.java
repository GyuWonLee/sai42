package a509.sai42.notice.outbox;

import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.reanalysis.api.NoticeReadyStateSource;

/**
 * {@link NoticeReadyStateSource}의 BE2 구현. 신청 단위 003은 부모 공고 003의 품질 전이·채택(S0)을 따른다(A안·B7).
 * 호출자 트랜잭션(BE3 접수 TX)에 참여한다(잠금은 호출자 순서를 따른다).
 */
@Component
public class NoticeReadyStateAdapter implements NoticeReadyStateSource {

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeReadyStateAdapter(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<CurrentTransition> currentTransition(UUID noticeVersionId) {
		return jdbc.query("""
			SELECT r.id, p.id AS parent_id, p.overall_status, p.current_transition_seq, t.id AS transition_id
			FROM opportunity_revision r
			JOIN opportunity_revision p ON p.id = COALESCE(r.parent_opportunity_revision_id, r.id)
			JOIN processing_run t ON t.opportunity_revision_id = p.id AND t.event_type = 'QUALITY_TRANSITION'
			     AND t.transition_seq = p.current_transition_seq
			WHERE r.id = :rev
			""", new MapSqlParameterSource("rev", noticeVersionId), (rs, n) -> new CurrentTransition(
			rs.getObject("id", UUID.class), rs.getObject("parent_id", UUID.class), rs.getString("overall_status"),
			rs.getObject("transition_id", UUID.class), rs.getLong("current_transition_seq"))).stream().findFirst();
	}

	@Override
	@Transactional(readOnly = true)
	public String checkAdoption(UUID noticeVersionId, long pointerSeq, UUID bundleId) {
		// 묶음은 불변이라 저장된 content_hash로 같은 판정 함수를 부른다(묶음이 없으면 해시 NULL → 함수가 판정)
		return jdbc.queryForObject("""
			SELECT fn_be2_check_current_adoption(p.id, :seq, :bundle,
			         (SELECT b.content_hash FROM notice_adoption_bundle b WHERE b.id = :bundle AND b.opportunity_revision_id = p.id))
			FROM opportunity_revision r
			JOIN opportunity_revision p ON p.id = COALESCE(r.parent_opportunity_revision_id, r.id)
			WHERE r.id = :rev
			""", new MapSqlParameterSource("rev", noticeVersionId).addValue("seq", pointerSeq).addValue("bundle", bundleId),
			String.class);
	}
}
