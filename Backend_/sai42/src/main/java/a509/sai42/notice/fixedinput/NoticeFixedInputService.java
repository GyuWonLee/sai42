package a509.sai42.notice.fixedinput;

import java.math.BigDecimal;
import java.sql.Date;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.notice.structuring.ReviewAggregationAutoRule;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.notice.fixedinput.NoticeFixedInput.Adoption;
import a509.sai42.notice.fixedinput.NoticeFixedInput.Area;
import a509.sai42.notice.fixedinput.NoticeFixedInput.CoreTask;
import a509.sai42.notice.fixedinput.NoticeFixedInput.Criterion;
import a509.sai42.notice.fixedinput.NoticeFixedInput.EvaluationGroup;
import a509.sai42.notice.fixedinput.NoticeFixedInput.Rule;
import a509.sai42.notice.fixedinput.NoticeFixedInput.Weight;

/**
 * BE3 분석용 고정 공고 입력 조회(DB-10 2단계, BE2 공개 API). BE3는 BE2 테이블을 직접 읽지 않고 이것을 부른다.
 *
 * <p>읽는 범위: 요청 버전(신청 단위면 부모 공고 버전)의 <b>현재 채택 묶음</b>(S0 → B). 영역별로 S2가 채택한 결과 세트(R)의 행만
 * 쓴다. 한 버전에 R이 여럿일 수 있으므로 "버전의 행 전부"를 읽지 않는다. 채택 전이면 모든 영역 NOT_READY.</p>
 *
 * <p>영역 판정: 채택된 R의 영역 행에 항목이 있으면 READY_DATA, 항목 0이고 영역 상태가 정상 처리(SUCCEEDED·
 * NOT_FOUND_IN_PROCESSED_INPUT)면 EMPTY_CONFIRMED, 그 밖(채택 안 됨·실패·부분)은 NOT_READY(목록 비움).</p>
 *
 * <p>배점 미확인 평가(11-16, BE3 안 가): S2가 평가를 배점 미확인으로 채택했으면(증명 {@code evaluationPointsUnconfirmed}) 평가는
 * 항목 0건 EMPTY_CONFIRMED(사유 {@value #EVALUATION_POINTS_UNCONFIRMED}, proofRef = S2)로 넘긴다. BE3는 배점 합 100이 아니면
 * 분석 전체를 보류하기 때문이다.</p>
 *
 * <p>호출자 트랜잭션에 참여한다(BE3가 접수 재검사와 같은 TX에서 읽으면 같은 스냅숏).</p>
 */
@Service
public class NoticeFixedInputService {

	static final String ELIGIBILITY_AREA = "ELIGIBILITY";
	static final String EVALUATION_AREA = "EVALUATION";
	/** 배점 미확인으로 채택한 평가를 항목 0건으로 넘길 때의 사유. */
	public static final String EVALUATION_POINTS_UNCONFIRMED = "EVALUATION_POINTS_UNCONFIRMED";
	static final String TASK_AREA = "TASK";
	static final String SUBMISSION_AREA = "BID_SUBMISSION";
	private static final Set<String> PROCESSED = Set.of("SUCCEEDED", "NOT_FOUND_IN_PROCESSED_INPUT");

	private final NamedParameterJdbcTemplate jdbc;

	public NoticeFixedInputService(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@Transactional(readOnly = true)
	public NoticeFixedInput fixedInput(UUID noticeVersionId) {
		Map<String, Object> v = version(noticeVersionId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		return build(noticeVersionId, v, adoption((UUID) v.get("requirement_revision_id")));
	}

	/**
	 * 특정 채택 묶음의 고정 입력(BE3 분석 상세 8.2 표시용, 11-10 합의). 현재 포인터가 아니라 포인터 이력에서 찾는다.
	 * <ul>
	 *   <li>묶음 내용은 {@code bundleId}로 정해진다. {@code pointerSeq}는 요구 버전의 포인터 이력에 (버전, pointerSeq, bundleId)
	 *       조합이 있는지 확인하는 데 쓴다(같은 묶음이 A → B → A처럼 이력에 두 번 나올 수 있다).</li>
	 *   <li>영역 상태·목록은 {@link #fixedInput(UUID)}와 같은 규칙으로 그 묶음 내용에서 계산한다. 공고의 현재 상태는 보지 않는다.</li>
	 *   <li>돌려주는 {@code adoption.pointerSeq}는 요청값이다.</li>
	 * </ul>
	 *
	 * @param noticeVersionId 신청 단위 버전 또는 부모 공고 버전
	 * @return 버전이 없거나, 이력에 그 조합이 없으면(다른 버전의 묶음 포함) empty
	 */
	@Transactional(readOnly = true)
	public Optional<NoticeFixedInput> fixedInput(UUID noticeVersionId, UUID bundleId, long pointerSeq) {
		Optional<Map<String, Object>> v = version(noticeVersionId);
		if (v.isEmpty()) {
			return Optional.empty();
		}
		Adoption adoption = adoptionAt((UUID) v.get().get("requirement_revision_id"), bundleId, pointerSeq);
		return adoption == null ? Optional.empty() : Optional.of(build(noticeVersionId, v.get(), adoption));
	}

	private Optional<Map<String, Object>> version(UUID noticeVersionId) {
		return jdbc.queryForList("""
			SELECT r.opportunity_id, r.revision_no, r.input_hash, r.structure_version, r.canonical_hash,
			       COALESCE(r.parent_opportunity_revision_id, r.id) AS requirement_revision_id,
			       COALESCE(p.revision_no, r.revision_no) AS requirement_revision_no
			FROM opportunity_revision r LEFT JOIN opportunity_revision p ON p.id = r.parent_opportunity_revision_id
			WHERE r.id = :rev
			""", new MapSqlParameterSource("rev", noticeVersionId)).stream().findFirst();
	}

	/** 포인터 이력의 (버전, pointerSeq, bundleId) 조합. 없으면 null. */
	private Adoption adoptionAt(UUID revision, UUID bundleId, long pointerSeq) {
		return jdbc.query("""
			SELECT b.id, h.pointer_seq, b.content_hash, b.task_readiness, b.task_selection_id, b.weight_package_id,
			       w.weight_mode
			FROM notice_adoption_pointer_history h
			JOIN notice_adoption_bundle b ON b.id = h.adoption_bundle_id
			LEFT JOIN notice_weight_package w ON w.id = b.weight_package_id
			WHERE h.opportunity_revision_id = :rev AND h.pointer_seq = :seq AND h.adoption_bundle_id = :bundle
			""", new MapSqlParameterSource("rev", revision).addValue("seq", pointerSeq).addValue("bundle", bundleId),
			(rs, n) -> new Adoption(rs.getObject("id", UUID.class), rs.getLong("pointer_seq"),
				rs.getString("content_hash"), rs.getString("task_readiness"),
				rs.getObject("task_selection_id", UUID.class), rs.getObject("weight_package_id", UUID.class),
				rs.getString("weight_mode"))).stream().findFirst().orElse(null);
	}

	private NoticeFixedInput build(UUID noticeVersionId, Map<String, Object> v, Adoption adoption) {
		UUID requirementRevision = (UUID) v.get("requirement_revision_id");
		Area eligibility = area(adoption, ELIGIBILITY_AREA);
		Area evaluation = area(adoption, EVALUATION_AREA);
		if (NoticeFixedInput.READY_DATA.equals(evaluation.status()) && evaluationPointsUnconfirmed(adoption)) {
			// 배점 미확인으로 채택한 평가(S2 증명 evaluationPointsUnconfirmed): BE3는 배점 합이 100이 아니면 분석 전체를 보류하므로
			// 평가 항목 0건 확정(proofRef = S2)으로 넘긴다. BE3 "평가 항목 없음" 경로로 점수 없이 게시된다(BE3 11-16 안 가)
			evaluation = new Area(EVALUATION_AREA, NoticeFixedInput.EMPTY_CONFIRMED, evaluation.sourceStatus(),
				EVALUATION_POINTS_UNCONFIRMED);
		}
		Area tasks = coreTaskDecision(adoption, area(adoption, TASK_AREA));
		Area submissions = area(adoption, SUBMISSION_AREA);
		List<Rule> rules = eligibility.ready() ? rules(adoption, requirementRevision) : List.of();
		List<Criterion> criteria = evaluation.ready() && !EVALUATION_POINTS_UNCONFIRMED.equals(evaluation.reason())
			? criteria(adoption, requirementRevision) : List.of();
		// R item_count counts evaluation prose, not the derived 012 criteria. Only a matching,
		// immutable automatic-review proof may establish an empty derived criterion set.
		if (NoticeFixedInput.READY_DATA.equals(evaluation.status()) && criteria.isEmpty()
			&& evaluationReviewedWithoutBlocks(adoption)) {
			evaluation = new Area(EVALUATION_AREA, NoticeFixedInput.EMPTY_CONFIRMED,
				evaluation.sourceStatus(), "EVALUATION_POINTS_NOT_FOUND");
		}
		List<CoreTask> coreTasks = adoption != null && adoption.taskSelectionId() != null && tasks.ready()
			? coreTasks(adoption.taskSelectionId()) : List.of();
		List<Weight> weights = adoption != null && adoption.weightPackageId() != null && tasks.ready()
			? weights(adoption.weightPackageId()) : List.of();
		return new NoticeFixedInput((UUID) v.get("opportunity_id"), noticeVersionId,
			((Number) v.get("revision_no")).longValue(), requirementRevision,
			((Number) v.get("requirement_revision_no")).longValue(), (String) v.get("input_hash"),
			(String) v.get("structure_version"), (String) v.get("canonical_hash"), adoption, eligibility, evaluation,
			tasks, submissions, rules, criteria, groups(criteria), coreTasks, weights);
	}

	/**
	 * 고정 입력의 자격 영역만(BE3 회사 단위 필요 정보 API의 ruleTargets용). 채택 판정·010 필터는 {@link #fixedInput}과 같다.
	 *
	 * @param noticeId       그 버전의 공고(신청 단위면 신청 단위 공고)
	 * @param parentNoticeId 신청 단위면 부모 공고, 아니면 noticeId와 같다
	 * @param rules          자격 영역이 READY_DATA일 때만 채택 묶음의 010, 그 외 빈 목록
	 */
	public record EligibilityInput(UUID noticeId, UUID noticeVersionId, UUID parentNoticeId, Area eligibility,
								   List<Rule> rules) {
	}

	/** @return 버전이 없으면 empty */
	@Transactional(readOnly = true)
	public Optional<EligibilityInput> eligibilityInput(UUID noticeVersionId) {
		List<Map<String, Object>> found = jdbc.queryForList("""
			SELECT r.opportunity_id, COALESCE(p.opportunity_id, r.opportunity_id) AS parent_opportunity_id,
			       COALESCE(r.parent_opportunity_revision_id, r.id) AS requirement_revision_id
			FROM opportunity_revision r LEFT JOIN opportunity_revision p ON p.id = r.parent_opportunity_revision_id
			WHERE r.id = :rev
			""", new MapSqlParameterSource("rev", noticeVersionId));
		if (found.isEmpty()) {
			return Optional.empty();
		}
		Map<String, Object> v = found.getFirst();
		UUID requirementRevision = (UUID) v.get("requirement_revision_id");
		Adoption adoption = adoption(requirementRevision);
		Area eligibility = area(adoption, ELIGIBILITY_AREA);
		List<Rule> rules = eligibility.ready() ? rules(adoption, requirementRevision) : List.of();
		return Optional.of(new EligibilityInput((UUID) v.get("opportunity_id"), noticeVersionId,
			(UUID) v.get("parent_opportunity_id"), eligibility, rules));
	}

	private Adoption adoption(UUID revision) {
		return jdbc.query("""
			SELECT b.id, p.pointer_seq, b.content_hash, b.task_readiness, b.task_selection_id, b.weight_package_id,
			       w.weight_mode
			FROM notice_adoption_pointer p
			JOIN notice_adoption_bundle b ON b.id = p.adoption_bundle_id
			LEFT JOIN notice_weight_package w ON w.id = b.weight_package_id
			WHERE p.opportunity_revision_id = :rev
			""", new MapSqlParameterSource("rev", revision), (rs, n) -> new Adoption(rs.getObject("id", UUID.class),
			rs.getLong("pointer_seq"), rs.getString("content_hash"), rs.getString("task_readiness"),
			rs.getObject("task_selection_id", UUID.class), rs.getObject("weight_package_id", UUID.class),
			rs.getString("weight_mode"))).stream().findFirst().orElse(null);
	}

	/** 채택 묶음의 S2가 평가를 배점 미확인으로 채택했는지(자동 집계 증명 {@code evaluationPointsUnconfirmed=true}). */
	private boolean evaluationPointsUnconfirmed(Adoption adoption) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (
			    SELECT 1 FROM notice_adoption_bundle b
			    JOIN notice_review_proof p ON p.review_snapshot_id = b.review_snapshot_id
			        AND p.proof_kind = 'REQUIRED_INPUTS_COMPLETE' AND p.proof_status = 'PASSED'
			    WHERE b.id = :bundle AND p.proof_json @> '{"evaluationPointsUnconfirmed": true}'::jsonb)
			""", new MapSqlParameterSource("bundle", adoption.bundleId()), Boolean.class));
	}

	private boolean evaluationReviewedWithoutBlocks(Adoption adoption) {
		Boolean proven = jdbc.queryForObject("""
			SELECT count(*) > 0 AND bool_and(coalesce(
			    rs.set_status = 'SEALED' AND rs.processing_run_id IS NOT NULL
			    AND s.aggregation_policy_version = :policy
			    AND p.proof_status = 'PASSED'
			    AND p.proof_json @> jsonb_build_object(
			        'rule', CAST(:policy AS text), 'resultSetId', rs.id::text,
			        'processingRunId', rs.processing_run_id::text,
			        'adoptedAreas', jsonb_build_array('EVALUATION'),
			        'areaBlocks', '{}'::jsonb, 'notAdopted', '{}'::jsonb)
			    AND NOT jsonb_exists(p.proof_json->'areaBlocks', 'EVALUATION')
			    AND NOT jsonb_exists(p.proof_json->'notAdopted', 'EVALUATION'), false))
			FROM notice_adoption_bundle b
			JOIN notice_review_snapshot s ON s.id = b.review_snapshot_id
			JOIN notice_review_area_adoption a ON a.review_snapshot_id = s.id AND a.area = 'EVALUATION'
			JOIN notice_result_set rs ON rs.id = a.result_set_id
			LEFT JOIN notice_review_proof p ON p.review_snapshot_id = s.id
			    AND p.proof_kind = 'REQUIRED_INPUTS_COMPLETE'
			WHERE b.id = :bundle
			""", new MapSqlParameterSource("bundle", adoption.bundleId())
				.addValue("policy", ReviewAggregationAutoRule.POLICY_VERSION), Boolean.class);
		return Boolean.TRUE.equals(proven);
	}

	private Area area(Adoption adoption, String name) {
		if (adoption == null) {
			return new Area(name, NoticeFixedInput.NOT_READY, null, "NO_ADOPTION");
		}
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT a.area_status, a.item_count
			FROM notice_adoption_bundle b
			JOIN notice_review_area_adoption raa ON raa.review_snapshot_id = b.review_snapshot_id AND raa.area = :area
			LEFT JOIN notice_result_set_area a ON a.result_set_id = raa.result_set_id AND a.area = :area
			WHERE b.id = :bundle
			ORDER BY a.area_status
			""", new MapSqlParameterSource("bundle", adoption.bundleId()).addValue("area", name));
		if (rows.isEmpty()) {
			return new Area(name, NoticeFixedInput.NOT_READY, null, "AREA_NOT_ADOPTED");
		}
		List<String> statuses = new ArrayList<>();
		boolean allProcessed = true;
		long items = 0;
		for (Map<String, Object> row : rows) {
			String status = (String) row.get("area_status");
			statuses.add(status == null ? "MISSING" : status);
			allProcessed &= status != null && PROCESSED.contains(status);
			items += row.get("item_count") == null ? 0 : ((Number) row.get("item_count")).longValue();
		}
		String source = String.join(",", statuses);
		if (!allProcessed) {
			return new Area(name, NoticeFixedInput.NOT_READY, source, "AREA_NOT_PROCESSED");
		}
		return items > 0 ? new Area(name, NoticeFixedInput.READY_DATA, source, null)
			: new Area(name, NoticeFixedInput.EMPTY_CONFIRMED, source, "NONE_FOUND");
	}

	/**
	 * 과업 행이 있는데(READY_DATA) 채택된 핵심 과업 키가 없을 때의 판정(BE3 11-07 확정).
	 * <ul>
	 *   <li>같은 묶음의 S3가 묶음의 S2를 참조하고, 미해결 0, 채택 0, 채택된 TASK 영역의 과업 011마다 S3에서 사유 있는 EXCLUDED면
	 *       {@code EMPTY_CONFIRMED}·{@value #REASON_NO_CORE_TASKS_CONFIRMED}(검수에서 핵심 과업 0개 확정).</li>
	 *   <li>S3가 없거나 위 조건을 못 채우면 {@code NOT_READY}·{@value #REASON_CORE_TASKS_NOT_SELECTED}(보류).</li>
	 *   <li>채택된 핵심 과업 키가 하나라도 있으면 그대로 READY_DATA.</li>
	 * </ul>
	 */
	private Area coreTaskDecision(Adoption adoption, Area tasks) {
		if (adoption == null || !tasks.ready()) {
			return tasks;
		}
		if (adoption.taskSelectionId() == null) {
			return new Area(tasks.name(), NoticeFixedInput.NOT_READY, tasks.sourceStatus(), REASON_CORE_TASKS_NOT_SELECTED);
		}
		MapSqlParameterSource p = new MapSqlParameterSource("sel", adoption.taskSelectionId())
			.addValue("bundle", adoption.bundleId()).addValue("area", TASK_AREA);
		Map<String, Object> s3 = jdbc.queryForMap("""
			SELECT s.unresolved_count,
			       (s.review_snapshot_id = b.review_snapshot_id) AS same_review,
			       (SELECT count(*) FROM notice_core_task_selection_item i
			        WHERE i.task_selection_id = s.id AND i.core_task_key IS NOT NULL) AS adopted
			FROM notice_core_task_selection s JOIN notice_adoption_bundle b ON b.id = :bundle
			WHERE s.id = :sel
			""", p);
		if (((Number) s3.get("adopted")).longValue() > 0) {
			return tasks;
		}
		// 대상 011 = TASK 영역으로 채택한 R의 과업·산출물 전부(B1 TASK·DELIVERABLE, AI 검토 R1)
		Long notExcluded = jdbc.queryForObject("""
			SELECT count(*) FROM requirement q
			WHERE q.result_set_id IN (%s) AND q.requirement_type IN ('TASK', 'DELIVERABLE')
			  AND NOT EXISTS (SELECT 1 FROM notice_core_task_selection_item i
			                  WHERE i.task_selection_id = :sel AND i.requirement_id = q.id AND i.disposition = 'EXCLUDED'
			                    AND btrim(coalesce(i.reason, '')) <> '')
			""".formatted(ADOPTED_SETS), p, Long.class);
		boolean confirmed = Boolean.TRUE.equals(s3.get("same_review"))
			&& ((Number) s3.get("unresolved_count")).intValue() == 0 && notExcluded != null && notExcluded == 0;
		return confirmed
			? new Area(tasks.name(), NoticeFixedInput.EMPTY_CONFIRMED, tasks.sourceStatus(), REASON_NO_CORE_TASKS_CONFIRMED)
			: new Area(tasks.name(), NoticeFixedInput.NOT_READY, tasks.sourceStatus(), REASON_CORE_TASKS_NOT_SELECTED);
	}

	/** 과업 영역 사유: 검수에서 핵심 과업 0개 확정. */
	public static final String REASON_NO_CORE_TASKS_CONFIRMED = "NO_CORE_TASKS_CONFIRMED";

	/** 과업 영역 사유: 과업은 있으나 핵심 과업 미선정(보류). */
	public static final String REASON_CORE_TASKS_NOT_SELECTED = "CORE_TASKS_NOT_SELECTED";

	private static final String ADOPTED_SETS = """
		SELECT raa.result_set_id FROM notice_adoption_bundle b
		JOIN notice_review_area_adoption raa ON raa.review_snapshot_id = b.review_snapshot_id AND raa.area = :area
		WHERE b.id = :bundle
		""";

	private List<Rule> rules(Adoption adoption, UUID revision) {
		return jdbc.query("""
			SELECT e.id, e.parent_rule_id, e.item_id, e.rule_kind, e.logical_operator, e.rule_order, e.title,
			       e.description, e.predicate_json::text AS predicate, e.required_value_json::text AS required_value,
			       e.application_scope, e.is_mandatory, e.review_required, e.subject_role, e.basis_date
			FROM eligibility_rule e
			WHERE e.opportunity_revision_id = :rev AND e.result_set_id IN (%s)
			ORDER BY e.rule_order, e.item_id
			""".formatted(ADOPTED_SETS), new MapSqlParameterSource("rev", revision)
			.addValue("bundle", adoption.bundleId()).addValue("area", ELIGIBILITY_AREA), (rs, n) -> {
			Date basis = rs.getDate("basis_date");
			return new Rule(rs.getObject("id", UUID.class), rs.getObject("parent_rule_id", UUID.class),
				rs.getString("item_id"), rs.getString("rule_kind"), rs.getString("logical_operator"),
				rs.getInt("rule_order"), rs.getString("title"), rs.getString("description"), rs.getString("predicate"),
				rs.getString("required_value"), rs.getString("application_scope"), rs.getBoolean("is_mandatory"),
				rs.getBoolean("review_required"), rs.getString("subject_role"), basis == null ? null : basis.toLocalDate());
		});
	}

	private List<Criterion> criteria(Adoption adoption, UUID revision) {
		List<Map<String, Object>> rows = jdbc.queryForList("""
			SELECT c.id, c.parent_criterion_id, c.item_id, c.criterion_order, c.title, c.description,
			       c.official_points, c.scoring_method_text, c.evaluation_stage, c.is_disqualifying,
			       c.official_threshold_json::text AS threshold
			FROM evaluation_criterion c
			WHERE c.opportunity_revision_id = :rev AND c.result_set_id IN (%s)
			ORDER BY c.criterion_order, c.item_id
			""".formatted(ADOPTED_SETS), new MapSqlParameterSource("rev", revision)
			.addValue("bundle", adoption.bundleId()).addValue("area", EVALUATION_AREA));
		Set<Object> parents = new HashSet<>();
		rows.forEach(r -> {
			if (r.get("parent_criterion_id") != null) {
				parents.add(r.get("parent_criterion_id"));
			}
		});
		Map<UUID, UUID> parentOf = new HashMap<>();
		Map<UUID, String> ownStage = new HashMap<>();
		for (Map<String, Object> r : rows) {
			parentOf.put((UUID) r.get("id"), (UUID) r.get("parent_criterion_id"));
			ownStage.put((UUID) r.get("id"), (String) r.get("evaluation_stage"));
		}
		List<Criterion> criteria = new ArrayList<>();
		for (Map<String, Object> r : rows) {
			UUID id = (UUID) r.get("id");
			criteria.add(new Criterion(id, (UUID) r.get("parent_criterion_id"),
				(String) r.get("item_id"), ((Number) r.get("criterion_order")).intValue(), (String) r.get("title"),
				(String) r.get("description"), (BigDecimal) r.get("official_points"),
				(String) r.get("scoring_method_text"), effectiveStage(id, parentOf, ownStage),
				(Boolean) r.get("is_disqualifying"), (String) r.get("threshold"), !parents.contains(id)));
		}
		return List.copyOf(criteria);
	}

	/**
	 * 고정 입력의 평가 단계(BE3 11-09 리뷰): 012에는 원문 라벨만 저장하고, 라벨이 없는 항목은 가장 가까운 상위 그룹의
	 * 단계를 따른다(예: 기술평가 G0 아래 배점 항목 I1·I2 → 기술평가). 상위로 올라가도 라벨이 없으면 null(미지정)로 남긴다.
	 * 같은 묶음 안의 부모만 따른다(부모가 목록에 없으면 거기서 멈춤). 순환 참조는 저장 제약상 없지만 방문 집합으로 막는다.
	 */
	static String effectiveStage(UUID id, Map<UUID, UUID> parentOf, Map<UUID, String> ownStage) {
		Set<UUID> seen = new HashSet<>();
		for (UUID current = id; current != null && ownStage.containsKey(current) && seen.add(current);
			current = parentOf.get(current)) {
			String stage = ownStage.get(current);
			if (stage != null && !stage.isBlank()) {
				return stage;
			}
		}
		return null;
	}

	/** 평가 묶음(evaluation_stage, 상위 그룹 단계를 따른 값)별 합. 단계를 확인할 수 없는 항목은 null 묶음. */
	static List<EvaluationGroup> groups(List<Criterion> criteria) {
		Map<String, BigDecimal[]> sums = new LinkedHashMap<>();
		Map<String, int[]> counts = new LinkedHashMap<>();
		for (Criterion c : criteria) {
			String key = c.evaluationStage();
			BigDecimal[] s = sums.computeIfAbsent(key, k -> new BigDecimal[] {BigDecimal.ZERO, BigDecimal.ZERO});
			int[] k = counts.computeIfAbsent(key, x -> new int[2]);
			if (c.leaf()) {
				k[0]++;
				if (c.officialPoints() == null) {
					k[1]++;
				} else {
					s[0] = s[0].add(c.officialPoints());
				}
			}
			if (c.parentCriterionId() == null && c.officialPoints() != null) {
				s[1] = s[1].add(c.officialPoints());
			}
		}
		List<EvaluationGroup> groups = new ArrayList<>();
		sums.forEach((stage, s) -> groups.add(new EvaluationGroup(stage, s[0].stripTrailingZeros(),
			s[1].stripTrailingZeros(), counts.get(stage)[0], counts.get(stage)[1])));
		return List.copyOf(groups);
	}

	private List<CoreTask> coreTasks(UUID taskSelectionId) {
		return jdbc.query("""
			SELECT i.requirement_id, i.core_task_key, i.disposition, i.merged_into_key, i.reason,
			       i.evidence_refs_json::text AS evidence, q.requirement_type, q.title, q.description, q.is_mandatory,
			       q.requiredness, q.required_condition
			FROM notice_core_task_selection_item i
			JOIN requirement q ON q.id = i.requirement_id AND q.result_set_id = i.result_set_id
			WHERE i.task_selection_id = :sel
			ORDER BY q.requirement_order, q.item_id
			""", new MapSqlParameterSource("sel", taskSelectionId), (rs, n) -> new CoreTask(
			rs.getObject("requirement_id", UUID.class), rs.getString("core_task_key"), rs.getString("disposition"),
			rs.getString("merged_into_key"), rs.getString("reason"), rs.getString("requirement_type"),
			rs.getString("title"), rs.getString("description"), rs.getBoolean("is_mandatory"),
			rs.getString("requiredness"), rs.getString("required_condition"), rs.getString("evidence")));
	}

	private List<Weight> weights(UUID weightPackageId) {
		return jdbc.query("""
			SELECT core_task_key, weight_text, weight, source_value, source_unit
			FROM notice_weight_package_item WHERE weight_package_id = :pkg ORDER BY core_task_key
			""", new MapSqlParameterSource("pkg", weightPackageId), (rs, n) -> new Weight(rs.getString(1),
			rs.getString(2), rs.getBigDecimal(3), rs.getString(4), rs.getString(5)));
	}
}
