package a509.sai42.notice.fixedinput;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * BE3 분석에 쓰는 고정 공고 입력(DB-10 2단계). 한 공고 버전(신청 단위면 부모 공고 버전의 채택)에 대해 <b>채택 묶음이 고른 결과만</b> 담는다.
 *
 * <ul>
 *   <li>영역마다 {@link Area#status()}로 "데이터 있음 / 정상 0건 / 미준비"를 명시한다(nullable만으로 미준비를 표현하지 않음,
 *       BE3 11-05). NOT_READY 영역의 목록은 비어 있고 분석 입력으로 쓰면 안 된다.</li>
 *   <li>채택이 없으면 {@link #adoption()}이 null이고 모든 영역이 NOT_READY다.</li>
 *   <li>004 배점·채점 방식은 원천 그대로(NULL 포함, 대체값 없음). 방식 코드(QUALITATIVE 등)는 BE3가 정한다(BE3 11-06).</li>
 * </ul>
 *
 * @param noticeId             요청한 버전의 002(신청 단위면 단위 id)
 * @param noticeVersionId      요청한 003
  * @param requirementVersionId 요구·채택을 읽은 003(신청 단위면 부모 공고 003, B7)
 * @param requirementVersionNo 그 003의 revision_no
 */
public record NoticeFixedInput(UUID noticeId, UUID noticeVersionId, long noticeVersionNo, UUID requirementVersionId,
							   long requirementVersionNo,
							   String inputHash, String structureVersion, String canonicalHash, Adoption adoption,
							   Area eligibility, Area evaluation, Area tasks, Area submissions,
							   List<Rule> eligibilityRules, List<Criterion> evaluationCriteria,
							   List<EvaluationGroup> evaluationGroups, List<CoreTask> coreTasks, List<Weight> weights) {

	public static final String READY_DATA = "READY_DATA";
	public static final String EMPTY_CONFIRMED = "EMPTY_CONFIRMED";
	public static final String NOT_READY = "NOT_READY";

	/**
	 * @param bundleId      채택 묶음(B) — READY 이벤트의 ready.bundle.bundleId와 같다
	 * @param pointerSeq    채택 포인터 세대
	 * @param taskReadiness 묶음의 과업 준비 상태(원값)
	 * @param weightMode    가중치 방식(원값). 가중치 묶음이 없으면 null
	 */
	public record Adoption(UUID bundleId, long pointerSeq, String contentHash, String taskReadiness,
						   UUID taskSelectionId, UUID weightPackageId, String weightMode) {
	}

	/**
	 * @param status       READY_DATA / EMPTY_CONFIRMED / NOT_READY
	 * @param sourceStatus 채택된 결과 세트의 영역 상태 원값(여럿이면 쉼표). 채택 없음이면 null
	 * @param reason       READY_DATA가 아닐 때 사유: NO_ADOPTION(채택 전) · AREA_NOT_ADOPTED(검토가 이 영역을 채택하지 않음) ·
	 *                     AREA_NOT_PROCESSED(채택한 R의 영역 상태가 정상 처리가 아님) · NONE_FOUND(정상 처리·0건). READY_DATA면 null.
	 *                     과업 영역만: NO_CORE_TASKS_CONFIRMED(검수에서 핵심 과업 0개 확정, EMPTY_CONFIRMED) ·
	 *                     CORE_TASKS_NOT_SELECTED(과업은 있으나 핵심 과업 미선정, NOT_READY)
	 */
	public record Area(String name, String status, String sourceStatus, String reason) {

		public boolean ready() {
			return READY_DATA.equals(status);
		}
	}

	/** 010 자격 규칙(원값). predicate·requiredValue는 JSON 문자열 그대로. */
	public record Rule(UUID ruleId, UUID parentRuleId, String itemId, String kind, String logicalOperator, int order,
					   String title, String description, String predicateJson, String requiredValueJson,
					   String applicationScope, boolean mandatory, boolean reviewRequired, String subjectRole,
					   LocalDate basisDate) {
	}

	/**
	 * 004 평가 항목(원값).
	 *
	 * @param officialPoints    배점. 원천에 없으면 null(적격/부적격·배점 미기재)
	 * @param scoringMethodText 채점 방식 원문. 없으면 null
	 * @param evaluationStage   평가 묶음(예: 기술·가격). 012 원문 라벨, 없으면 가장 가까운 상위 그룹의 라벨(11-09), 그래도 없으면 null
	 * @param leaf              이 목록 안에 자식이 없는 항목
	 */
	public record Criterion(UUID criterionId, UUID parentCriterionId, String itemId, int order, String title,
							String description, BigDecimal officialPoints, String scoringMethodText,
							String evaluationStage, Boolean disqualifying, String thresholdJson, boolean leaf) {
	}

	/**
	 * 평가 묶음별 합산(BE3 11-06 요청: 기술·가격이 각각 100점인 공고 구분). 묶음 = evaluation_stage, 없으면 null.
	 *
	 * @param leafPointsSum     배점 있는 잎 항목 배점 합
	 * @param topLevelPointsSum 최상위 항목(부모 없음) 배점 합. 원천이 묶음 소계를 최상위로 줄 때 대조용
	 * @param unscoredLeafCount 배점 없는 잎 항목 수(채점 잎에서 빠짐)
	 */
	public record EvaluationGroup(String stage, BigDecimal leafPointsSum, BigDecimal topLevelPointsSum, int leafCount,
								  int unscoredLeafCount) {
	}

	/**
	 * S3 핵심 과업 선정 항목 + 011 요구 원문.
	 *
	 * @param requiredness      MANDATORY / OPTIONAL / CONDITIONAL / UNKNOWN(011 원값, AI가 주기 전 UNKNOWN)
	 * @param requiredCondition CONDITIONAL일 때 조건 원문, 그 밖은 null
	 */
	public record CoreTask(UUID requirementId, String coreTaskKey, String disposition, String mergedIntoKey,
						   String reason, String requirementType, String title, String description, boolean mandatory,
						   String requiredness, String requiredCondition, String evidenceRefsJson) {
	}

	/** S4 가중치 항목. */
	public record Weight(String coreTaskKey, String weightText, BigDecimal weight, String sourceValue,
						 String sourceUnit) {
	}
}
