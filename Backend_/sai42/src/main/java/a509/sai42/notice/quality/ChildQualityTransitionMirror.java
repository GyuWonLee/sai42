package a509.sai42.notice.quality;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.entity.IdGenerator;

/**
 * 신청 단위 A안 — 부모 공고 버전의 015 품질 전이(QT)를 자식 단위 버전에 같은 seq·같은 봉투로 복사한다(BE3 11-06).
 *
 * <ul>
 *   <li>BE3 101 무결성 가드는 분석 003(= 단위 003)에 속한 015 행을 요구하고, 최종화는 자식 {@code current_transition_seq}와 그 015 seq
 *       일치를 요구한다. BE2 003 품질 정합 규칙(현재 품질 = 같은 seq 015의 next)도 자식에 똑같이 적용된다.</li>
 *   <li>복사 행: actor {@code SYSTEM}/{@value #ACTOR_REF}, reason {@value #REASON_CODE}, 멱등 키 {@code mirror:<부모 키>},
 *       {@code input_refs_json} = {@code [{"type":"PARENT_QUALITY_TRANSITION","id":<부모 015 id>}]}. 정책 버전·발생 시각·이전/다음 봉투는
 *       부모와 같다.</li>
 *   <li>자식 003의 {@code overall_status}·{@code quality_state_json}·{@code current_transition_seq}를 부모 전이의 next·seq로 맞춘다.</li>
 *   <li>호출자 트랜잭션 안에서만(부모 003 FOR UPDATE 뒤). 자식은 id 순으로 잠근다.</li>
 * </ul>
 */
@Component
public class ChildQualityTransitionMirror {

	public static final String REASON_CODE = "MIRROR_OF_PARENT";
	public static final String ACTOR_REF = "notice-application-unit";
	public static final String KEY_PREFIX = "mirror:";
	public static final String PARENT_REF_TYPE = "PARENT_QUALITY_TRANSITION";

	private final NamedParameterJdbcTemplate jdbc;

	public ChildQualityTransitionMirror(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 부모의 새 전이 1건을 그 부모에 달린 모든 자식 단위 버전에 복사한다. 자식의 현재 seq가 {@code 부모 seq - 1}이 아니면 거절한다.
	 *
	 * @return 복사한 자식 수
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public int mirrorTransition(UUID parentRevisionId, UUID parentRunId) {
		Objects.requireNonNull(parentRevisionId, "parentRevisionId");
		Objects.requireNonNull(parentRunId, "parentRunId");
		long seq = jdbc.queryForObject("""
			SELECT transition_seq FROM processing_run
			WHERE id = :run AND opportunity_revision_id = :parent AND event_type = 'QUALITY_TRANSITION'
			""", new MapSqlParameterSource().addValue("run", parentRunId).addValue("parent", parentRevisionId), Long.class);
		List<Map<String, Object>> children = jdbc.queryForList("""
			SELECT id, current_transition_seq FROM opportunity_revision
			WHERE parent_opportunity_revision_id = :parent ORDER BY id FOR UPDATE
			""", new MapSqlParameterSource("parent", parentRevisionId));
		for (Map<String, Object> child : children) {
			UUID childId = (UUID) child.get("id");
			long childSeq = ((Number) child.get("current_transition_seq")).longValue();
			if (childSeq != seq - 1) {
				throw new IllegalStateException("자식 단위 버전의 품질 seq가 부모와 맞지 않습니다: child=" + childId + ", childSeq="
					+ childSeq + ", parentSeq=" + seq);
			}
			copy(parentRunId, childId);
			syncCurrent(childId, parentRunId);
		}
		return children.size();
	}

	/**
	 * 새로 만든 자식 단위 버전에 부모의 품질 전이 이력 전체를 seq 순으로 복사하고 현재 품질·seq를 부모 최신 전이와 맞춘다.
	 *
	 * @return 복사한 전이 수
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public int copyHistory(UUID parentRevisionId, UUID childRevisionId) {
		Objects.requireNonNull(parentRevisionId, "parentRevisionId");
		Objects.requireNonNull(childRevisionId, "childRevisionId");
		List<UUID> runs = jdbc.queryForList("""
			SELECT id FROM processing_run
			WHERE opportunity_revision_id = :parent AND event_type = 'QUALITY_TRANSITION' ORDER BY transition_seq
			""", new MapSqlParameterSource("parent", parentRevisionId), UUID.class);
		if (runs.isEmpty()) {
			throw new IllegalStateException("부모 공고 버전에 품질 전이가 없습니다: " + parentRevisionId);
		}
		for (UUID run : runs) {
			copy(run, childRevisionId);
		}
		syncCurrent(childRevisionId, runs.getLast());
		return runs.size();
	}

	private void copy(UUID parentRunId, UUID childRevisionId) {
		int inserted = jdbc.update("""
			INSERT INTO processing_run (id, opportunity_revision_id, document_id, event_type, policy_version, input_refs_json,
			    transition_seq, idempotency_key, previous_quality_json, next_quality_json, actor_type, actor_ref,
			    occurred_at, reason_code, reason_text)
			SELECT :id, :child, NULL, 'QUALITY_TRANSITION', p.policy_version,
			       jsonb_build_array(jsonb_build_object('type', :refType, 'id', p.id::text)),
			       p.transition_seq, :keyPrefix || p.idempotency_key, p.previous_quality_json, p.next_quality_json,
			       'SYSTEM', :actorRef, p.occurred_at, :reasonCode, '부모 공고 버전 품질 전이 복사(신청 단위)'
			FROM processing_run p WHERE p.id = :parentRun AND p.event_type = 'QUALITY_TRANSITION'
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("child", childRevisionId)
			.addValue("refType", PARENT_REF_TYPE).addValue("keyPrefix", KEY_PREFIX).addValue("actorRef", ACTOR_REF)
			.addValue("reasonCode", REASON_CODE).addValue("parentRun", parentRunId));
		if (inserted != 1) {
			throw new IllegalStateException("부모 품질 전이를 찾지 못했습니다: " + parentRunId);
		}
	}

	private void syncCurrent(UUID childRevisionId, UUID parentRunId) {
		jdbc.update("""
			UPDATE opportunity_revision c
			SET overall_status = p.next_quality_json ->> 'overall_status',
			    quality_state_json = p.next_quality_json -> 'quality_state_json',
			    current_transition_seq = p.transition_seq
			FROM processing_run p
			WHERE c.id = :child AND p.id = :parentRun
			""", new MapSqlParameterSource().addValue("child", childRevisionId).addValue("parentRun", parentRunId));
	}
}
