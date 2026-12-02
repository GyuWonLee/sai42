package a509.sai42.analysis.llm.api;
import java.math.BigDecimal;
import java.util.*;
/** Second-stage result as parsed from the provider. Totals are never taken from here; BE3 recomputes them. */
public record ScoringResponse(UUID scoringRequestId,String planHash,List<ItemScore> officialScores,List<ItemScore> bonusScores,List<String> inputLimitations,
                              RecommendationSummary recommendationSummary) {
    /** scoring-response-v2(11-10): 화면에 보여 줄 추천 이유 한 문장의 최대 길이. */
    public static final int SUMMARY_MAX_LENGTH=80;
    /**
     * 추천 이유 한 문장(scoring-response-v2). 새 판단이 아니라 점수를 받은 항목이 이미 인용한 기업 근거를 다시 말한 것이다.
     * 근거가 없으면 응답 전체에서 null이다. 점수·등급·순위는 담지 않는다(검증기가 형식을 확인한다).
     */
    public record RecommendationSummary(String text,List<EvidenceRef> evidence) {
        public RecommendationSummary { if(text==null || text.isBlank()) throw new IllegalArgumentException("summary text"); evidence=EvidenceRef.sorted(evidence); }
    }
    /** scoring-response-v1: 추천 이유 없음. */
    public ScoringResponse(UUID scoringRequestId,String planHash,List<ItemScore> officialScores,List<ItemScore> bonusScores,List<String> inputLimitations) {
        this(scoringRequestId,planHash,officialScores,bonusScores,inputLimitations,null);
    }
    public enum EvaluationStatus { EVALUATED, NOT_EVALUABLE }
    /** itemRef is the criterionId text for official items and the criterion code for bonus items. */
    public record ItemScore(String itemRef,EvaluationStatus status,BigDecimal score,String reason,List<EvidenceRef> evidence) {
        public ItemScore { if(itemRef==null || itemRef.isBlank()) throw new IllegalArgumentException("itemRef"); Objects.requireNonNull(status);
            evidence=EvidenceRef.sorted(evidence); }
    }
    public ScoringResponse {
        Objects.requireNonNull(scoringRequestId);
        officialScores=List.copyOf(officialScores); bonusScores=List.copyOf(bonusScores); inputLimitations=List.copyOf(inputLimitations);
    }
}
