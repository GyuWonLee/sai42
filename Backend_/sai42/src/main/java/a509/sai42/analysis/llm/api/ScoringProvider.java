package a509.sai42.analysis.llm.api;
import java.util.*;
/** Second-stage provider port, deliberately separate from classification so either stage can change alone. */
public interface ScoringProvider {
    ScoringOutcome score(ScoringRequest request);
    default void validateConfiguration(AssessmentExecutionManifest.ProviderStage stage,AssessmentExecutionManifest.Budget budget) {}
    /** 원장 경로(11-11): 요청만 만든다. 보내는 일은 {@link RecordedChatCalls}가 한다. */
    default RecordedChatCalls.Prepared prepare(ScoringRequest request) {
        throw new UnsupportedOperationException("This scoring provider has no recorded path");
    }
    /** 원장 경로(11-11): 원장에 보관된 응답을 해석한다. */
    default ScoringOutcome outcome(RecordedChatCalls.Prepared prepared,ChatCompletionGateway.Completion completion) {
        throw new UnsupportedOperationException("This scoring provider has no recorded path");
    }
    /** Evidence text is re-sent per item from the fixed input; no reliance on provider memory. */
    /**
     * @param qualitativeRatio 정성 비율 채점 분기(scoring-qualitative-ratio-v1, 11-12). 참이면 정책이 있고 가산 항목이 없으며
     *                         전체 공식 잎에 PRICE 외 정량 잎이 없어야 한다({@link OfficialScoringPolicy#noNonPriceQuantitativeLeaves}).
     *                         이때 모델 항목은 정성 항목뿐이다. 한 공고에서 점수 방식과 비율 방식을 섞지 않는다.
     */
    record ScoringRequest(UUID scoringRequestId,ScoringPlan plan,Map<EvidenceRef,AllowedEvidence> evidenceTexts,boolean includeEligibilityContext, List<ClassificationInput.OfficialCriterion> officialContext, OfficialScoringPolicy scoringPolicy,
                          boolean qualitativeRatio,boolean qualitativeEstimate,String noticeDates,
                          Map<UUID,Map<String,Object>> evidenceRecords,List<ClassificationInput.Task> coreTasks,String companyScale,String noticeScale) {
        /**
         * 사업 규모(noticeScale: 공고 금액, 정렬된 JSON 문자열, 11-17) 없이 만드는 요청. scoring-v6 요청에만 싣는 참고 문맥이며
         * 검증·재검증은 쓰지 않는다.
         */
        public ScoringRequest(UUID scoringRequestId,ScoringPlan plan,Map<EvidenceRef,AllowedEvidence> evidenceTexts,boolean includeEligibilityContext, List<ClassificationInput.OfficialCriterion> officialContext, OfficialScoringPolicy scoringPolicy,
                              boolean qualitativeRatio,boolean qualitativeEstimate,String noticeDates,
                              Map<UUID,Map<String,Object>> evidenceRecords,List<ClassificationInput.Task> coreTasks,String companyScale) {
            this(scoringRequestId,plan,evidenceTexts,includeEligibilityContext,officialContext,scoringPolicy,qualitativeRatio,qualitativeEstimate,noticeDates,evidenceRecords,coreTasks,companyScale,null);
        }
        /**
         * 핵심 과업(coreTasks)·기업 규모(companyScale, 정렬된 JSON 문자열) 없이 만드는 요청. 둘 다 scoring-v6 요청에만 싣는 참고 문맥이며
         * 검증·재검증은 쓰지 않는다(11-16).
         */
        public ScoringRequest(UUID scoringRequestId,ScoringPlan plan,Map<EvidenceRef,AllowedEvidence> evidenceTexts,boolean includeEligibilityContext, List<ClassificationInput.OfficialCriterion> officialContext, OfficialScoringPolicy scoringPolicy,
                              boolean qualitativeRatio,boolean qualitativeEstimate,String noticeDates,Map<UUID,Map<String,Object>> evidenceRecords) {
            this(scoringRequestId,plan,evidenceTexts,includeEligibilityContext,officialContext,scoringPolicy,qualitativeRatio,qualitativeEstimate,noticeDates,evidenceRecords,List.of(),null);
        }
        /** 회사 근거별 실적 요약(evidenceRecords, scoring-v6 요청에만 싣는다) 없이 만드는 요청. 검증·재검증은 쓰지 않는다. */
        public ScoringRequest(UUID scoringRequestId,ScoringPlan plan,Map<EvidenceRef,AllowedEvidence> evidenceTexts,boolean includeEligibilityContext, List<ClassificationInput.OfficialCriterion> officialContext, OfficialScoringPolicy scoringPolicy,
                              boolean qualitativeRatio,boolean qualitativeEstimate,String noticeDates) {
            this(scoringRequestId,plan,evidenceTexts,includeEligibilityContext,officialContext,scoringPolicy,qualitativeRatio,qualitativeEstimate,noticeDates,Map.of());
        }
        /** 공고 날짜(noticeDates, scoring-v6 요청에만 싣는 정렬된 JSON 문자열) 없이 만드는 요청. 검증·재검증은 날짜를 쓰지 않는다. */
        public ScoringRequest(UUID scoringRequestId,ScoringPlan plan,Map<EvidenceRef,AllowedEvidence> evidenceTexts,boolean includeEligibilityContext, List<ClassificationInput.OfficialCriterion> officialContext, OfficialScoringPolicy scoringPolicy,
                              boolean qualitativeRatio,boolean qualitativeEstimate) {
            this(scoringRequestId,plan,evidenceTexts,includeEligibilityContext,officialContext,scoringPolicy,qualitativeRatio,qualitativeEstimate,null);
        }
        /** 정성 추정 범위를 쓰지 않는 요청(scoring-v5 이전). */
        public ScoringRequest(UUID scoringRequestId,ScoringPlan plan,Map<EvidenceRef,AllowedEvidence> evidenceTexts,boolean includeEligibilityContext, List<ClassificationInput.OfficialCriterion> officialContext, OfficialScoringPolicy scoringPolicy,
                              boolean qualitativeRatio) {
            this(scoringRequestId,plan,evidenceTexts,includeEligibilityContext,officialContext,scoringPolicy,qualitativeRatio,false);
        }
        public ScoringRequest(UUID scoringRequestId,ScoringPlan plan,Map<EvidenceRef,AllowedEvidence> evidenceTexts,boolean includeEligibilityContext, List<ClassificationInput.OfficialCriterion> officialContext, OfficialScoringPolicy scoringPolicy) {
            this(scoringRequestId,plan,evidenceTexts,includeEligibilityContext,officialContext,scoringPolicy,false);
        }
        public ScoringRequest(UUID scoringRequestId,ScoringPlan plan,Map<EvidenceRef,AllowedEvidence> evidenceTexts,boolean includeEligibilityContext, List<ClassificationInput.OfficialCriterion> officialContext) {
            this(scoringRequestId,plan,evidenceTexts,includeEligibilityContext,officialContext,null);
        }
        public ScoringRequest(UUID scoringRequestId,ScoringPlan plan,Map<EvidenceRef,AllowedEvidence> evidenceTexts,boolean includeEligibilityContext) {
            this(scoringRequestId,plan,evidenceTexts,includeEligibilityContext,List.of());
        }
        public ScoringRequest { coreTasks=coreTasks==null?List.of():List.copyOf(coreTasks); evidenceRecords=evidenceRecords==null?Map.of():Collections.unmodifiableMap(new TreeMap<>(evidenceRecords));
            officialContext=List.copyOf(officialContext); Objects.requireNonNull(scoringRequestId); Objects.requireNonNull(plan); evidenceTexts=Collections.unmodifiableMap(new TreeMap<>(evidenceTexts));
            if(plan.planHash()==null) throw new IllegalArgumentException("Plan must be sealed before scoring");
            if(qualitativeRatio && (scoringPolicy==null || !plan.bonusItems().isEmpty() || !scoringPolicy.noNonPriceQuantitativeLeaves(officialContext)))
                throw new IllegalArgumentException("Qualitative ratio scoring needs a policy, no bonus items and no non-price quantitative leaf");
            if(qualitativeEstimate && (scoringPolicy==null || qualitativeRatio))
                throw new IllegalArgumentException("Qualitative estimate scoring needs a policy and never mixes with ratio scoring"); }
        /**
         * 모델에 보낼 공식 항목. 점수 방식: 정책이 정량으로 둔 평가 가능 항목. 정성 추정(scoring-v6)이면 방식 코드가 QUALITATIVE이고
         * 정책도 정성이며 배점이 양수인 평가 가능 항목을 함께 보낸다({@link QualitativeEstimateBand}). 비율 방식: 방식 코드가 QUALITATIVE이고
         * 정책도 정성이며 배점이 양수인 평가 가능 항목(계약 maxScore &gt; 0). PRICE·PROPOSAL 등은 계획에서 이미 보류돼 있다.
         */
        public List<ScoringPlan.OfficialItem> modelOfficialItems() {
            if(qualitativeRatio) return plan.scorableOfficialItems().stream()
                .filter(item -> "QUALITATIVE".equals(item.method()) && scoringPolicy.criteria().containsKey(item.criterionId())
                    && !scoringPolicy.quantitative(item.criterionId()) && item.maxScore().signum() > 0).toList();
            return plan.officialItems().stream()
                .filter(item -> item.evaluable()
                    ? scoringPolicy == null || scoringPolicy.quantitative(item.criterionId()) || estimated(item)
                    : sourceBandOnly(item)).toList();
        }
        /**
         * 정성 추정 요청(scoring-v6, 11-16)에서 회사 근거가 없어 평가 불가로 계획된 정량 항목(예: 신용등급 근거 없는 재무구조)인지.
         * 원문이 최저·미제출 구간 점수를 정해 두었으면 모델이 그 점수를 근거 없이 줄 수 있으므로 함께 보낸다. 방식 코드 QUANTITATIVE,
         * 정책도 정량, 배점 양수이고 그 기준의 고정 공고 근거가 있어야 한다(양수 점수에 공고 근거를 붙인다). PRICE는 계획에서 이미 보류돼 있다.
         */
        public boolean sourceBandOnly(ScoringPlan.OfficialItem item) {
            return qualitativeEstimate && !item.evaluable() && "QUANTITATIVE".equals(item.method())
                && scoringPolicy.criteria().containsKey(item.criterionId()) && scoringPolicy.quantitative(item.criterionId())
                && item.maxScore().signum() > 0
                && officialContext.stream().anyMatch(c -> c.criterionId().equals(item.criterionId()) && !c.noticeEvidence().isEmpty());
        }
        /** 정성 추정 범위로 모델이 채점하는 항목인지(정성 추정 요청, 방식·정책 모두 정성, 배점 양수). */
        public boolean estimated(ScoringPlan.OfficialItem item) {
            return qualitativeEstimate && "QUALITATIVE".equals(item.method()) && scoringPolicy.criteria().containsKey(item.criterionId())
                && !scoringPolicy.quantitative(item.criterionId()) && item.maxScore().signum() > 0;
        }
    }
    record ScoringOutcome(ScoringResponse response,String rawResponse,String requestSha256,String modelVersion,String promptVersion,ChatCompletionGateway.WirePayload wire) {
        public ScoringOutcome(ScoringResponse response,String rawResponse,String requestSha256,String modelVersion,String promptVersion) {
            this(response,rawResponse,requestSha256,modelVersion,promptVersion,null);
        }
        public ScoringOutcome { Objects.requireNonNull(response); Objects.requireNonNull(rawResponse);
            if(!CanonicalHashing.isSha256Hex(requestSha256)) throw new IllegalArgumentException("requestSha256");
            if(modelVersion==null || modelVersion.isBlank() || promptVersion==null || promptVersion.isBlank()) throw new IllegalArgumentException("versions"); }
    }
}
