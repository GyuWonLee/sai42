package a509.sai42.notice.fixedinput;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 9.6 과업 근거(BE3 11-09 요청 {@code CoreTask.evidenceSpanIds}): 채택 과업(S3 대표 011)마다 대표 행과 그 대표로 MERGED된
 * 구성원 행의 013(DIRECT·EQUIVALENT)이 가리키는 009 id의 합집합. 같은 009는 한 번만, 순서는 009 id 오름차순(Java
 * {@link UUID#compareTo}, BE3 11-10 요청). BE3 포트 {@code CoreTask}에 칸이 생기면 어댑터가 이 값을 그대로 싣는다.
 * 근거가 없는 과업은 빈 목록. 근거 0건 과업을 READY로 내보내지 않는 가드는 포트 칸 추가와 함께 넣는다(BE3 협의).
 */
@Component
public class CoreTaskEvidenceSpans {

	private final NamedParameterJdbcTemplate jdbc;

	public CoreTaskEvidenceSpans(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** @return 대표 011 id → 009 id 목록(대표 순서는 고정 입력 과업 순서) */
	public Map<UUID, List<UUID>> evidenceSpanIds(NoticeFixedInput fixed) {
		Map<String, UUID> representativeByKey = new LinkedHashMap<>();
		for (NoticeFixedInput.CoreTask t : fixed.coreTasks()) {
			if (t.coreTaskKey() != null) {
				representativeByKey.putIfAbsent(t.coreTaskKey(), t.requirementId());
			}
		}
		Map<UUID, UUID> representativeOf = new HashMap<>();
		for (NoticeFixedInput.CoreTask t : fixed.coreTasks()) {
			if (representativeByKey.containsValue(t.requirementId())) {
				representativeOf.put(t.requirementId(), t.requirementId());
			} else if (t.mergedIntoKey() != null && representativeByKey.containsKey(t.mergedIntoKey())) {
				representativeOf.put(t.requirementId(), representativeByKey.get(t.mergedIntoKey()));
			}
		}
		Map<UUID, Set<UUID>> spans = new LinkedHashMap<>();
		representativeByKey.values().forEach(r -> spans.put(r, new LinkedHashSet<>()));
		if (!representativeOf.isEmpty()) {
			jdbc.query("""
				SELECT e.entity_id, e.evidence_span_id
				FROM entity_evidence e JOIN evidence_span s ON s.id = e.evidence_span_id
				WHERE e.entity_type = 'REQUIREMENT' AND e.link_role IN ('DIRECT', 'EQUIVALENT') AND e.entity_id IN (:ids)
				ORDER BY s.span_key, e.evidence_span_id
				""", new MapSqlParameterSource("ids", representativeOf.keySet()), rs -> {
				UUID representative = representativeOf.get(rs.getObject("entity_id", UUID.class));
				spans.get(representative).add(rs.getObject("evidence_span_id", UUID.class));
			});
		}
		Map<UUID, List<UUID>> result = new LinkedHashMap<>();
		spans.forEach((r, ids) -> {
			List<UUID> sorted = new ArrayList<>(ids);
			sorted.sort(UUID::compareTo);
			result.put(r, List.copyOf(sorted));
		});
		return result;
	}

	/**
	 * 자격 규칙 근거(BE3 {@code EligibilityRule.evidenceSpanIds}, BE2 11-12 회신): 010 규칙 노드마다 그 노드 자신의
	 * 013(ELIGIBILITY_RULE, DIRECT = 노드 evidenceKeys·EQUIVALENT = equivalentEvidenceKeys)이 가리키는 009 id의 합집합.
	 * 자식 노드 근거는 합치지 않는다(자체 근거가 없는 AND·OR 묶음 노드는 빈 목록). 같은 009는 한 번만, 순서는 소문자 UUID 문자열 오름차순
	 * (BE3 봉투 {@code eligibilityRules[].noticeEvidenceIds}와 같은 형식, BE3 생성자도 다시 정렬한다).
	 *
	 * @return 규칙 id → 009 id 목록. 요청한 모든 규칙이 키로 있다(근거 없으면 빈 목록)
	 */
	public Map<UUID, List<UUID>> ruleEvidenceSpanIds(List<UUID> ruleIds) {
		Map<UUID, Set<UUID>> spans = new LinkedHashMap<>();
		ruleIds.forEach(r -> spans.put(r, new LinkedHashSet<>()));
		if (!spans.isEmpty()) {
			jdbc.query("""
				SELECT e.entity_id, e.evidence_span_id
				FROM entity_evidence e
				WHERE e.entity_type = 'ELIGIBILITY_RULE' AND e.link_role IN ('DIRECT', 'EQUIVALENT') AND e.entity_id IN (:ids)
				""", new MapSqlParameterSource("ids", spans.keySet()), rs -> {
				spans.get(rs.getObject("entity_id", UUID.class)).add(rs.getObject("evidence_span_id", UUID.class));
			});
		}
		Map<UUID, List<UUID>> result = new LinkedHashMap<>();
		spans.forEach((r, ids) -> {
			List<UUID> sorted = new ArrayList<>(ids);
			sorted.sort(java.util.Comparator.comparing(UUID::toString));
			result.put(r, List.copyOf(sorted));
		});
		return result;
	}

	/**
	 * 이 채택 묶음이 TASK 영역으로 채택한 R에 과업 013(REQUIREMENT, DIRECT·EQUIVALENT)이 한 건이라도 있는지(BE3 11-10 과업 근거 상태 합의).
	 * 과업과 산출물을 가리지 않는다. 산출물 013이라도 있으면 013 도입 뒤 R이라 "013 없음"으로 보지 않는다.
	 * 013은 R이 OPEN일 때만 넣을 수 있고 봉인 뒤 바뀌지 않으므로, 같은 묶음이면 언제 물어도 같은 값이다. 조회 장애는 예외로 올린다.
	 *
	 * @return 채택이 없으면 false
	 */
	public boolean adoptionHasRequirementEvidence(NoticeFixedInput fixed) {
		if (fixed.adoption() == null) {
			return false;
		}
		Boolean found = jdbc.queryForObject("""
			SELECT EXISTS (
			    SELECT 1 FROM notice_adoption_bundle b
			    JOIN notice_review_area_adoption raa ON raa.review_snapshot_id = b.review_snapshot_id AND raa.area = 'TASK'
			    JOIN entity_evidence e ON e.result_set_id = raa.result_set_id
			    WHERE b.id = :bundle AND e.entity_type = 'REQUIREMENT' AND e.link_role IN ('DIRECT', 'EQUIVALENT'))
			""", new MapSqlParameterSource("bundle", fixed.adoption().bundleId()), Boolean.class);
		return Boolean.TRUE.equals(found);
	}
}
