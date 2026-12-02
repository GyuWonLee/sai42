package a509.sai42.analysis.input;
import java.math.BigDecimal;
import java.util.*;

/**
 * BE2 구현 포트: 현재 채택 묶음이 고른 R의 행만 고정 입력으로 준다(신청 단위는 부모 공고 채택).
 * BE3 소비 형태이며 BE2 공개 DTO 확정 전 제안이다. 값은 원문 그대로(배점·방식 NULL 포함)이고 방식 코드·제외·재연결은 BE3가 정한다.
 *
 * <ul>
 *   <li>영역 상태: {@code READY_DATA}(자료 있음) / {@code EMPTY_CONFIRMED}(정상 0건, 세 증명 참조 필수) / {@code NOT_READY}(미준비, 목록 비움).
 *       채택 전이면 전부 NOT_READY다. BE3는 필요한 영역이 NOT_READY면 PLAN_NOT_READY로 끝내고 유료 호출을 하지 않는다.</li>
 *   <li>평가 묶음({@code evaluationStage}): BE3는 묶음마다 잎 배점 합 100을 검사하고 TECHNICAL만 채점, PRICE 잎은 보류한다.</li>
 * </ul>
 */
public interface NoticeFixedInputSource {
    Optional<FixedInput> fixedInput(UUID noticeVersionId);
    /**
     * 특정 채택 묶음의 고정 입력. 분석 상세(8.2)에서 분석 당시의 과업·평가 항목 이름과 배점을 보여 줄 때만 쓴다.
     * 분석 실행 입력으로는 쓰지 않는다(실행은 항상 현재 채택 묶음인 {@link #fixedInput(UUID)}를 쓴다).
     * <ul>
     *   <li>재구조화로 새 R을 채택하면 011·012 ID가 모두 새로 발급되고, 재채택은 기존 분석을 무효화하지 않는다.
     *       그래서 재분석이 끝나기 전의 예전 분석은 현재 묶음에서 항목을 찾을 수 없다.</li>
     *   <li>묶음 내용은 {@code bundleId}만으로 정해진다(같은 묶음이 이력에 두 번 나오면 {@code contentHash}가 같다).
     *       {@code pointerSeq}는 포인터 이력에 (버전, pointerSeq, bundleId) 조합이 있는지 확인하는 데 쓴다.</li>
     *   <li>영역 상태는 그 묶음 내용으로 계산한 값이다. 공고의 현재 상태(취소·정정) 때문에 바뀌지 않는다.</li>
     * </ul>
     * 기본 구현은 포인터 이력을 볼 수 없으므로 현재 묶음이 요청과 <b>묶음·포인터 세대 모두</b> 같을 때만 값을 준다.
     * BE2 어댑터가 이력 검증으로 오버라이드한다(이력에 있으면 예전 묶음도 준다).
     *
     * @param noticeVersionId 분석이 고정할 때 받은 {@link FixedInput#noticeVersionId()} 그대로. 신청 단위 버전과 부모 버전 모두 받는다
     * @param bundleId        분석이 고정한 채택 묶음
     * @param pointerSeq      분석이 고정한 포인터 세대
     * @return 그 묶음의 내용. {@code noticeVersionId}·{@code bundleId}·{@code pointerSeq}는 요청값과 같다.
     *         묶음이 그 공고 버전의 것이 아니거나 포인터 이력에 없는 조합이면 empty. 조회 장애는 예외로 던진다
     */
    default Optional<FixedInput> fixedInput(UUID noticeVersionId, UUID bundleId, long pointerSeq) {
        Objects.requireNonNull(bundleId);
        return fixedInput(noticeVersionId).filter(current -> current.bundleId().equals(bundleId) && current.pointerSeq()==pointerSeq);
    }
    enum AreaStatus { READY_DATA, EMPTY_CONFIRMED, NOT_READY }
    enum StageKind { TECHNICAL, PRICE, OTHER }
    /**
     * 과업 영역 사유(BE3 11-07 확정, 과업 영역 전용 선택 필드). 없으면(null) 기존 의미 그대로다:
     * reason 없는 EMPTY_CONFIRMED는 원천 정상 0건으로만 해석한다.
     * <ul>
     *   <li>{@code NONE_FOUND}: 채택된 TASK 영역 정상 처리·0건(EMPTY_CONFIRMED, proofRef = S2)</li>
     *   <li>{@code NO_CORE_TASKS_CONFIRMED}: 검수에서 핵심 과업 0개 확정 — 같은 묶음의 S3가 그 S2를 참조, 채택 0·미해결 0,
     *       대상 과업마다 명시적 제외와 사유(EMPTY_CONFIRMED, proofRef = S2, taskSelectionId = S3)</li>
     *   <li>{@code CORE_TASKS_NOT_SELECTED}: 과업은 있으나 핵심 과업 미선정(S3 없음 또는 미해결 남음) — 보류(NOT_READY)</li>
     *   <li>{@code TASK_EVIDENCE_EMPTY}: 채택 과업 중 허용 공고 근거(013 DIRECT·EQUIVALENT → 009)가 0건인 과업이 있음 — 보류(NOT_READY).
     *       {@link CoreTask#evidenceSpanIds()} 칸과 함께 BE2가 가드로 준다</li>
     * </ul>
     */
    enum TaskAreaReason { NONE_FOUND, NO_CORE_TASKS_CONFIRMED, CORE_TASKS_NOT_SELECTED, TASK_EVIDENCE_EMPTY;
        boolean notReady() { return this==CORE_TASKS_NOT_SELECTED || this==TASK_EVIDENCE_EMPTY; }
    }
    /**
     * @param proofRef        EMPTY_CONFIRMED일 때 DB-05 세 증명(검토 ID 또는 묶음 내 증명 행 ID). 나머지는 null
     * @param reason          과업 영역 사유(선택, 과업 영역에만). 다른 영역은 null
     * @param taskSelectionId {@code NO_CORE_TASKS_CONFIRMED}일 때만 같은 묶음의 S3 id(BE3가 S3 → S2 참조를 대조). 나머지는 null
     */
    /**
     * 과업 근거 상태(과업 영역 전용). BE2가 봉인된 R과 S3 선택만으로 계산하므로 같은 묶음이면 같은 값이다.
     * <ul>
     *   <li>{@code ADOPTED_013}: 핵심 과업마다 013 근거가 있다({@link CoreTask#evidenceSpanIds()}가 모두 비어 있지 않음).</li>
     *   <li>{@code ADOPTION_HAS_NO_013}: TASK 영역으로 채택한 R 전체에 과업 013이 한 건도 없다(013 도입 전 봉인된 R). 모든 과업 근거가 비어 있다.
     *       9.6 대체 근거(1단계 추출 인용)를 쓸 수 있는 유일한 조건이다(AI 협의 11-10 5·6번).</li>
     * </ul>
     * 과업 영역이 {@code READY_DATA}일 때만 값이 있다. R에 013이 있는데 핵심 과업 근거가 비면 BE2가 {@code NOT_READY}(TASK_EVIDENCE_EMPTY)로 준다.
     * null은 "확인한 값 없음"이며 BE3는 근거가 빈 과업이 있으면 보류한다.
     */
    enum TaskEvidenceState { ADOPTED_013, ADOPTION_HAS_NO_013 }
    record Area(AreaStatus status,UUID proofRef,TaskAreaReason reason,UUID taskSelectionId,TaskEvidenceState taskEvidenceState) {
        public Area { Objects.requireNonNull(status);
            if(taskEvidenceState!=null && status!=AreaStatus.READY_DATA)
                throw new IllegalArgumentException("taskEvidenceState is only for READY_DATA");
            if(status==AreaStatus.EMPTY_CONFIRMED && proofRef==null) throw new IllegalArgumentException("EMPTY_CONFIRMED requires a proof reference");
            if(reason!=null) {
                AreaStatus expected=reason.notReady() ? AreaStatus.NOT_READY : AreaStatus.EMPTY_CONFIRMED;
                if(status!=expected) throw new IllegalArgumentException(reason+" requires "+expected);
            }
            if((reason==TaskAreaReason.NO_CORE_TASKS_CONFIRMED)!=(taskSelectionId!=null))
                throw new IllegalArgumentException("taskSelectionId is required only for NO_CORE_TASKS_CONFIRMED");
        }
        public Area(AreaStatus status,UUID proofRef,TaskAreaReason reason,UUID taskSelectionId) { this(status,proofRef,reason,taskSelectionId,null); }
        public Area(AreaStatus status,UUID proofRef) { this(status,proofRef,null,null,null); }
    }
    /**
     * 010 자격 규칙 원값. 구조(논리 연산·필수)는 BE3 EligibilityRule로 옮긴다.
     * BE2가 010 행의 비교 값을 그대로 전달하고 BE3 판정기가 해석한다.
     *
     * @param comparison          010 {@code comparison} JSON 원문(대상·연산자·단위·기준 시점 등). 공동수급 근거는 BE2가 009로 연결해 넣는다.
     *                            칸이 없는 옛 행이면 null이며, 없는 하위 칸은 빠진 채로 온다(BE2가 {@code NOT_SPECIFIED}로 채우지 않음)
     *                            → BE3는 칸 없음·모르는 값·형식 오류를 판정 불가로 처리한다
     * @param requiredValue       010 {@code requiredValue} JSON 원문(숫자·문자열·배열·객체 가능). 없으면 null
     * @param resultSchemaVersion 이 010 행을 만든 R의 {@code result_schema_version}(예: {@code postprocess/v2}). 해석 기준. 없으면 null
     * @param processorVersion    같은 R의 {@code processor_version}(추출 프로필·정책 버전 포함). 없으면 null
     * @param ruleType            010 {@code predicate_json.ruleType} 원문 문자열. 모르는 값도 바꾸지 않고 그대로 넘긴다.
     *                            없거나 문자열이 아니면 null, LOGICAL 노드는 보통 null. BE3는 {@code CONSORTIUM_CONDITION}만 쓴다
     */
    record EligibilityRule(UUID ruleId,UUID parentRuleId,String kind,String logicalOperator,boolean mandatory,String requirement,String applicationScope,
                           tools.jackson.databind.JsonNode comparison,tools.jackson.databind.JsonNode requiredValue,
                           String resultSchemaVersion,String processorVersion,List<UUID> evidenceSpanIds,String ruleType) {
        public EligibilityRule {
            Objects.requireNonNull(ruleId); Objects.requireNonNull(kind);
            if(comparison!=null && comparison.isNull()) comparison=null;
            if(requiredValue!=null && requiredValue.isNull()) requiredValue=null;
            if(comparison!=null && !comparison.isObject()) throw new IllegalArgumentException("comparison must be a JSON object");
            comparison=comparison==null?null:comparison.deepCopy();
            requiredValue=requiredValue==null?null:requiredValue.deepCopy();
            evidenceSpanIds=evidenceSpanIds==null?List.of():CoreTask.sortedSpans(evidenceSpanIds);
        }
        /** 조건 유형 칸 이전 형식(기존 호출). ruleType = null. */
        public EligibilityRule(UUID ruleId,UUID parentRuleId,String kind,String logicalOperator,boolean mandatory,String requirement,String applicationScope,
                               tools.jackson.databind.JsonNode comparison,tools.jackson.databind.JsonNode requiredValue,
                               String resultSchemaVersion,String processorVersion,List<UUID> evidenceSpanIds) {
            this(ruleId,parentRuleId,kind,logicalOperator,mandatory,requirement,applicationScope,comparison,requiredValue,resultSchemaVersion,
                processorVersion,evidenceSpanIds,null);
        }
        /**
         * 근거 칸 이전 형식(BE2 어댑터·기존 호출). 근거는 빈 목록이다.
         * 근거({@code evidenceSpanIds}): 010 자격 규칙 노드의 {@code evidenceKeys}(DIRECT)·{@code equivalentEvidenceKeys}(EQUIVALENT)가
         * 가리키는 009 id. 과업 근거와 같은 형식(중복 제거, 소문자 UUID 문자열 오름차순)이며 봉투 {@code eligibilityRules[].noticeEvidenceIds}에 실린다.
         */
        public EligibilityRule(UUID ruleId,UUID parentRuleId,String kind,String logicalOperator,boolean mandatory,String requirement,String applicationScope,
                               tools.jackson.databind.JsonNode comparison,tools.jackson.databind.JsonNode requiredValue,
                               String resultSchemaVersion,String processorVersion) {
            this(ruleId,parentRuleId,kind,logicalOperator,mandatory,requirement,applicationScope,comparison,requiredValue,resultSchemaVersion,
                processorVersion,List.of());
        }
        /** 비교 칸 이전 형식(BE2 어댑터·기존 호출). 비교 칸이 없으므로 서버 판정은 판정 불가가 된다. */
        public EligibilityRule(UUID ruleId,UUID parentRuleId,String kind,String logicalOperator,boolean mandatory,String requirement,String applicationScope) {
            this(ruleId,parentRuleId,kind,logicalOperator,mandatory,requirement,applicationScope,null,null,null,null);
        }
    }
    /**
     * 공고 날짜. 공고 버전(003) 단위이며 신청 단위 버전은 부모 공고 버전 값이다. 모르면 각 칸 null.
     *
     * @param noticePublishedAt         이 차수 게시일시(원문 {@code bidNtceDt}, 정정 차수면 정정일)
     * @param originalNoticePublishedAt 최초(000 차수) 게시일시. "공고일 기준" 판정은 이 값으로 한다. 000 차수면 위 값과 같다
     * @param registrationDeadlineAt    입찰 참가 등록 마감(11-11부터 저장, 옛 버전은 null → 입찰 마감 하나로 본다)
     * @param bidDeadlineAt             입찰 마감
     */
    record NoticeDates(java.time.Instant noticePublishedAt,java.time.Instant originalNoticePublishedAt,
                       java.time.Instant registrationDeadlineAt,java.time.Instant bidDeadlineAt) {
        public static final NoticeDates UNKNOWN=new NoticeDates(null,null,null,null);
        public NoticeDates {
            if(originalNoticePublishedAt!=null && noticePublishedAt!=null && originalNoticePublishedAt.isAfter(noticePublishedAt))
                throw new IllegalArgumentException("originalNoticePublishedAt must not be after noticePublishedAt");
        }
        /** "공고일 기준"에 쓸 날짜: 최초 게시일. 없으면 null(정정 차수인데 최초 게시일이 없으면 판정 불가). */
        public java.time.Instant noticeDateBasis() { return originalNoticePublishedAt; }
        /** 자격 기준일(등록 마감, 없으면 입찰 마감). 둘 다 없으면 null. */
        public java.time.Instant eligibilityDeadline() { return registrationDeadlineAt!=null?registrationDeadlineAt:bidDeadlineAt; }
    }
    /** 004 평가 항목 원값. {@code officialPoints}·{@code scoringMethodText}는 NULL 그대로. 잎 여부는 BE2 판단값이며 BE3가 재계산한다. */
    record EvaluationCriterion(UUID criterionId,UUID parentId,String evaluationStage,String title,String detail,BigDecimal officialPoints,
                               String unit,String scoringMethodText,boolean leaf,int displayOrder) {
        public EvaluationCriterion { Objects.requireNonNull(criterionId); Objects.requireNonNull(title);
            if(officialPoints!=null && officialPoints.signum()<0) throw new IllegalArgumentException("officialPoints must be >= 0"); }
    }
    /** 평가 묶음별 합산표(BE2 계산값, 대조용). 합 100 판정은 BE3가 항목 원값으로 다시 한다. */
    record StageSummary(String evaluationStage,StageKind kind,BigDecimal leafPointsSum,BigDecimal topLevelPointsSum,int unscoredLeafCount) {
        public StageSummary { Objects.requireNonNull(evaluationStage); Objects.requireNonNull(kind); }
    }
    /**
     * S3 핵심 과업(011 안정 ID).
     *
     * @param evidenceSpanIds 9.6 과업별 허용 공고 근거(11-09 BE3 제안 ②): 대표 011과 S3 MERGED 구성원 011의
     *                        013 DIRECT·EQUIVALENT가 가리키는 009의 합집합(채택 R 기준). 받을 때 중복을 없애고 소문자 UUID 문자열
     *                        오름차순으로 다시 정렬한다(BE3 봉투 규칙, Java {@code UUID.compareTo}와 다를 수 있음). BE2가 아직 채우지 않으면
     *                        빈 목록이며, 그동안 9.6은 기존 방식(1단계 추출 인용)을 쓴다. JSON에 칸이 없으면 빈 목록으로 읽는다
     */
    record CoreTask(UUID taskId,String purpose,String technology,String deliverables,String scope,List<UUID> evidenceSpanIds) {
        public CoreTask {
            Objects.requireNonNull(taskId); Objects.requireNonNull(purpose);
            evidenceSpanIds = evidenceSpanIds == null ? List.of() : sortedSpans(evidenceSpanIds);
        }
        /** BE2 칸 추가 전 호환(근거 없음 = 빈 목록). */
        public CoreTask(UUID taskId,String purpose,String technology,String deliverables,String scope) {
            this(taskId,purpose,technology,deliverables,scope,List.of());
        }
        static List<UUID> sortedSpans(List<UUID> spans) {
            var byText=new java.util.TreeMap<String,UUID>();
            for(UUID span:spans) byText.put(Objects.requireNonNull(span,"evidenceSpanIds must not contain null").toString(),span);
            return List.copyOf(byText.values());
        }
    }
    /** S4 가중치. {@code weight}가 없으면 공식 비중 없음 확인(DB-05)이며 BE3는 임의 동일 비중을 넣지 않는다. */
    record TaskWeight(UUID taskId,BigDecimal weight,String weightVersion,String basis) {
        public TaskWeight { Objects.requireNonNull(taskId); if(weight!=null && weight.signum()<0) throw new IllegalArgumentException("weight must be >= 0"); }
    }
    /**
     * 채택을 만든 규칙 버전. BE2가 S1~S4 행에 남긴 값을 그대로 주고, BE3는 101 고정 입력에 남겨 어떤 규칙으로
     * 분석했는지 추적한다(규칙 버전을 올리면 포인터 세대가 늘어 새 채택이 된다). 분석 판단에는 쓰지 않는다.
     * 해당 단계가 없으면 그 칸은 null이다(예: S3 없이 확정된 빈 과업은 {@code coreTaskSelection} 없음).
     * @param inputSelection    S1 입력 선택 규칙(예: {@code input-select-auto/v1})
     * @param reviewAggregation S2 검토 집계 규칙(예: {@code review-auto/v1})
     * @param coreTaskSelection S3 핵심 과업 선택 규칙(예: {@code core-task-auto/v1})
     * @param weights           S4 가중치 규칙(예: {@code equal-weight/v1})
     */
    record RuleVersions(String inputSelection,String reviewAggregation,String coreTaskSelection,String weights) {
        private static final java.util.regex.Pattern VERSION=java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/:-]{0,63}");
        public RuleVersions {
            for(String v:java.util.Arrays.asList(inputSelection,reviewAggregation,coreTaskSelection,weights))
                if(v!=null && !VERSION.matcher(v).matches()) throw new IllegalArgumentException("Invalid rule version: "+v);
            if(inputSelection==null && reviewAggregation==null && coreTaskSelection==null && weights==null)
                throw new IllegalArgumentException("RuleVersions needs at least one version; pass null instead");
        }
    }
    /**
     * @param contentHash  채택 묶음 내용 해시(READY 이벤트 값과 대조). BE3는 불투명 문자열로만 쓴다
     * @param ruleVersions 채택 규칙 버전(선택, BE2 11-11). 없으면 null(이전 형식)
     * @param dates        공고 날짜 4칸. 칸 이전 형식이면 {@link NoticeDates#UNKNOWN}
     */
    record FixedInput(UUID noticeVersionId,long revisionNo,UUID bundleId,long pointerSeq,String contentHash,
                      Area eligibilityArea,List<EligibilityRule> eligibilityRules,
                      Area criteriaArea,List<EvaluationCriterion> criteria,List<StageSummary> stages,
                      Area tasksArea,List<CoreTask> tasks,List<TaskWeight> weights,RuleVersions ruleVersions,NoticeDates dates) {
        /** 날짜 칸 이전 형식(BE2 어댑터·기존 호출). */
        public FixedInput(UUID noticeVersionId,long revisionNo,UUID bundleId,long pointerSeq,String contentHash,
                          Area eligibilityArea,List<EligibilityRule> eligibilityRules,
                          Area criteriaArea,List<EvaluationCriterion> criteria,List<StageSummary> stages,
                          Area tasksArea,List<CoreTask> tasks,List<TaskWeight> weights,RuleVersions ruleVersions) {
            this(noticeVersionId,revisionNo,bundleId,pointerSeq,contentHash,eligibilityArea,eligibilityRules,criteriaArea,criteria,stages,
                tasksArea,tasks,weights,ruleVersions,null);
        }
        /** 규칙 버전 칸 이전 형식(BE2 어댑터·기존 호출). */
        public FixedInput(UUID noticeVersionId,long revisionNo,UUID bundleId,long pointerSeq,String contentHash,
                          Area eligibilityArea,List<EligibilityRule> eligibilityRules,
                          Area criteriaArea,List<EvaluationCriterion> criteria,List<StageSummary> stages,
                          Area tasksArea,List<CoreTask> tasks,List<TaskWeight> weights) {
            this(noticeVersionId,revisionNo,bundleId,pointerSeq,contentHash,eligibilityArea,eligibilityRules,criteriaArea,criteria,stages,
                tasksArea,tasks,weights,null,null);
        }
        public FixedInput {
            dates=dates==null?NoticeDates.UNKNOWN:dates;
            Objects.requireNonNull(noticeVersionId); Objects.requireNonNull(bundleId); Objects.requireNonNull(contentHash);
            Objects.requireNonNull(eligibilityArea); Objects.requireNonNull(criteriaArea); Objects.requireNonNull(tasksArea);
            if(revisionNo<=0 || pointerSeq<=0) throw new IllegalArgumentException("revisionNo/pointerSeq must be >= 1");
            eligibilityRules=List.copyOf(eligibilityRules); criteria=List.copyOf(criteria); stages=List.copyOf(stages);
            tasks=List.copyOf(tasks); weights=List.copyOf(weights);
            requireEmptyUnlessReady(eligibilityArea,eligibilityRules.isEmpty(),"eligibility");
            requireEmptyUnlessReady(criteriaArea,criteria.isEmpty(),"criteria");
            requireEmptyUnlessReady(tasksArea,tasks.isEmpty(),"tasks");
            if(eligibilityArea.reason()!=null || criteriaArea.reason()!=null)
                throw new IllegalArgumentException("reason is only for the tasks area");
            if(eligibilityArea.taskEvidenceState()!=null || criteriaArea.taskEvidenceState()!=null)
                throw new IllegalArgumentException("taskEvidenceState is only for the tasks area");
            var state=tasksArea.taskEvidenceState();
            if(state==TaskEvidenceState.ADOPTED_013 && tasks.stream().anyMatch(t->t.evidenceSpanIds().isEmpty()))
                throw new IllegalArgumentException("ADOPTED_013 requires evidence for every core task");
            if(state==TaskEvidenceState.ADOPTION_HAS_NO_013 && tasks.stream().anyMatch(t->!t.evidenceSpanIds().isEmpty()))
                throw new IllegalArgumentException("ADOPTION_HAS_NO_013 requires every core task to be without 013 evidence");
        }
        private static void requireEmptyUnlessReady(Area area,boolean empty,String name) {
            if(area.status()!=AreaStatus.READY_DATA && !empty) throw new IllegalArgumentException(name+" must be empty unless READY_DATA");
            if(area.status()==AreaStatus.READY_DATA && empty) throw new IllegalArgumentException(name+" READY_DATA requires rows");
        }
        /** 분석에 필요한 세 영역이 모두 준비됐는지(EMPTY_CONFIRMED 포함). */
        public boolean ready() { return notReadyAreas().isEmpty(); }
        public List<String> notReadyAreas() {
            List<String> areas=new ArrayList<>();
            if(eligibilityArea.status()==AreaStatus.NOT_READY) areas.add("eligibility");
            if(criteriaArea.status()==AreaStatus.NOT_READY) areas.add("criteria");
            if(tasksArea.status()==AreaStatus.NOT_READY) areas.add("tasks");
            return areas;
        }
    }
}
