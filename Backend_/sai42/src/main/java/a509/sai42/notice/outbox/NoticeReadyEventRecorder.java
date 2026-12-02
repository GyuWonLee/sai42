package a509.sai42.notice.outbox;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * READY 이벤트 생산(READY 2판 1장 + 3판 확정). 부모 공고 003의 품질 전이가 READY에 도달한 같은 TX에서 부른다.
 *
 * <ul>
 *   <li>대상: 그 부모 003에 달린 FINALIZED 신청 단위 003 전부. 단위마다 basis 두 행.</li>
 *   <li>채택(S0)이 없으면 READY가 성립하지 않으므로(묶음·pointerSeq가 payload 필수) 행을 만들지 않고 0을 돌려준다.</li>
 *   <li>같은 전이 재저장은 UNIQUE로 기존 행, 하향 뒤 다시 READY는 새 seq라 새 사건.</li>
 * </ul>
 */
@Component
public class NoticeReadyEventRecorder {

	private static final Logger log = LoggerFactory.getLogger(NoticeReadyEventRecorder.class);

	private final NamedParameterJdbcTemplate jdbc;
	private final NoticeOutboxWriter writer;

	public NoticeReadyEventRecorder(NamedParameterJdbcTemplate jdbc, NoticeOutboxWriter writer) {
		this.jdbc = jdbc;
		this.writer = writer;
	}

	/** @return 기록(또는 기존)한 단위 버전 수 */
	@Transactional(propagation = Propagation.MANDATORY)
	public int recordReady(UUID parentRevisionId, UUID transitionId, long transitionSeq, Instant occurredAt) {
		List<Map<String, Object>> pointer = jdbc.queryForList("""
			SELECT adoption_bundle_id, pointer_seq FROM notice_adoption_pointer WHERE opportunity_revision_id = :rev
			""", new MapSqlParameterSource("rev", parentRevisionId));
		if (pointer.isEmpty()) {
			log.info("READY 전이지만 채택(S0)이 없어 READY 이벤트를 만들지 않습니다 revisionId={} seq={}", parentRevisionId,
				transitionSeq);
			return 0;
		}
		UUID bundle = (UUID) pointer.getFirst().get("adoption_bundle_id");
		long pointerSeq = ((Number) pointer.getFirst().get("pointer_seq")).longValue();
		List<Map<String, Object>> units = jdbc.queryForList("""
			SELECT r.id, r.opportunity_id, r.revision_no FROM opportunity_revision r
			WHERE r.parent_opportunity_revision_id = :rev AND r.revision_status = 'FINALIZED'
			ORDER BY r.opportunity_id
			""", new MapSqlParameterSource("rev", parentRevisionId));
		for (Map<String, Object> unit : units) {
			writer.recordVersionReady(new NoticeOutboxWriter.VersionReady((UUID) unit.get("opportunity_id"),
				(UUID) unit.get("id"), ((Number) unit.get("revision_no")).longValue(), parentRevisionId, transitionId,
				transitionSeq, bundle, pointerSeq, occurredAt));
		}
		return units.size();
	}
}
