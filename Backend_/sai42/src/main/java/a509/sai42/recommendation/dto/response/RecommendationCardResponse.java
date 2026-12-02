package a509.sai42.recommendation.dto.response;
import java.math.BigDecimal;
import java.util.UUID;
import com.fasterxml.jackson.annotation.JsonInclude;
import a509.sai42.analysis.api.PendingNoticeCorrection;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.recommendation.api.NoticeCardSource.Amount;
import a509.sai42.recommendation.api.NoticeCardSource.Deadline;
/**
 * API 8.1: ordered cards. 순위 숫자와 모델 원출력은 주지 않는다.
 * {@code pendingNoticeCorrection}: 정정 공고 관측 신호(FE 11-08, 카드 마감 옆 "정정 예정"). 없으면 null.
 * {@code score}: 추천 점수(11-10 공개 결정). 목록 정렬에 쓰는 값 그대로다. 없으면 null(칸은 항상 있음).
 * FE 11-11 요청 홈 카드 값(칸은 항상 있음):
 * {@code amount} 추정가격(배정예산 아님, 7.1 공고 목록과 같은 값·모양, 없으면 null),
 * {@code eligibilitySummary} 참가자격 충족률(해당 없음을 뺀 조건 수와 그중 충족 수, 9.x 상세 자격 조건 목록과 같은 기준),
 * {@code relatedProjectCount} 유사 실적 건수(과업 적합도에서 이 공고 과업과 직접·부분 관련으로 연결된 회사 실적 수, 같은 실적은 한 번).
 * 연결된 근거를 지금 열람할 수 없는 과업 결과가 있으면 null.
 * {@code parentNoticeId}(BE2·FE 11-13): BE2는 확정 공고마다 신청 단위를 1건 이상 만들고 BE3는 신청 단위로 분석하므로 {@code noticeId}는 신청 단위 id다.
 * 소속 공고(ANNOUNCEMENT) id를 준다(정상 데이터에서는 늘 값이 있고, 부모를 찾지 못하면 null, 칸은 항상 있음). FE는 {@code parentNoticeId ?? noticeId}로 7.1 공고 id와 잇는다.
 * 한 공고에 분류 번호가 여러 개면 카드가 여러 장이고 {@code title}은 모두 공고 제목과 같다.
 * {@code bidClassificationNo}(BE2 11-13): 그 신청 단위의 분류 번호(예 "1"), DEFAULT 단위면 null(칸은 항상 있음). 분류 이름은 원천에 없어 주지 않는다.
 */
public record RecommendationCardResponse(UUID recommendationId,UUID noticeId,UUID noticeVersionId,String title,
    String organization,String group,String eligibilityStatus,String taskFit,String representativeReason,
    boolean needsCompanyInput,boolean needsSourceReview,Deadline representativeDeadline,String jobStatus,
    String currentValidity,DataBasis dataBasis,long analysisVersion,
    @JsonInclude(JsonInclude.Include.ALWAYS) PendingNoticeCorrection pendingNoticeCorrection,
    @JsonInclude(JsonInclude.Include.ALWAYS) Score score,
    @JsonInclude(JsonInclude.Include.ALWAYS) Amount amount,
    @JsonInclude(JsonInclude.Include.ALWAYS) EligibilitySummary eligibilitySummary,
    @JsonInclude(JsonInclude.Include.ALWAYS) Integer relatedProjectCount,
    @JsonInclude(JsonInclude.Include.ALWAYS) UUID parentNoticeId,
    @JsonInclude(JsonInclude.Include.ALWAYS) String bidClassificationNo) {
    public RecommendationCardResponse(UUID recommendationId,UUID noticeId,UUID noticeVersionId,String title,
        String organization,String group,String eligibilityStatus,String taskFit,String representativeReason,
        boolean needsCompanyInput,boolean needsSourceReview,Deadline representativeDeadline,String jobStatus,
        String currentValidity,DataBasis dataBasis,long analysisVersion,PendingNoticeCorrection pendingNoticeCorrection,Score score,
        Amount amount,EligibilitySummary eligibilitySummary,Integer relatedProjectCount,UUID parentNoticeId) {
        this(recommendationId,noticeId,noticeVersionId,title,organization,group,eligibilityStatus,taskFit,representativeReason,
            needsCompanyInput,needsSourceReview,representativeDeadline,jobStatus,currentValidity,dataBasis,analysisVersion,pendingNoticeCorrection,score,
            amount,eligibilitySummary,relatedProjectCount,parentNoticeId,null);
    }
    public RecommendationCardResponse(UUID recommendationId,UUID noticeId,UUID noticeVersionId,String title,
        String organization,String group,String eligibilityStatus,String taskFit,String representativeReason,
        boolean needsCompanyInput,boolean needsSourceReview,Deadline representativeDeadline,String jobStatus,
        String currentValidity,DataBasis dataBasis,long analysisVersion,PendingNoticeCorrection pendingNoticeCorrection,Score score,
        Amount amount,EligibilitySummary eligibilitySummary,Integer relatedProjectCount) {
        this(recommendationId,noticeId,noticeVersionId,title,organization,group,eligibilityStatus,taskFit,representativeReason,
            needsCompanyInput,needsSourceReview,representativeDeadline,jobStatus,currentValidity,dataBasis,analysisVersion,pendingNoticeCorrection,score,
            amount,eligibilitySummary,relatedProjectCount,null,null);
    }
    /**
     * @param official 공식 평가 항목 점수 합계(평가된 잎 항목의 점수 합). 잎 배점 합계가 100인 공고만 채점하므로 0~100. 목록 1차 정렬 기준
     * @param bonus    가산 항목 점수 합계. 목록 2차 정렬 기준
     * @param total    official + bonus
     * @param notEvaluableItemCount 평가 불가(NOT_EVALUABLE)로 점수에서 빠진 공식 항목 수(FE 11-12 요청, "평가 불가 3개 항목(60점) 제외")
     * @param notEvaluablePoints    그 항목들의 배점 합(분석이 고정한 공고 항목 배점). 항목이 없으면 0, 배점을 확인할 수 없으면 null
     */
    public record Score(BigDecimal official,BigDecimal bonus,BigDecimal total,int notEvaluableItemCount,
        @JsonInclude(JsonInclude.Include.ALWAYS) BigDecimal notEvaluablePoints) {
        public Score {
            if(official==null || official.signum()<0 || bonus==null || bonus.signum()<0) throw new IllegalArgumentException("Invalid recommendation score");
            if(notEvaluableItemCount<0 || (notEvaluablePoints!=null && notEvaluablePoints.signum()<0)) throw new IllegalArgumentException("Invalid not-evaluable summary");
            total=finalTotal(official,bonus);
        }
        /**
         * 최종 총점(11-16 BE3 결정): official + bonus를 소수 첫째 자리에서 반올림한 정수. 항목 점수와 official·bonus 합은 소수 그대로 두고
         * 사용자에게 보이는 총점만 정수로 준다. 8.1 추천 목록과 8.2 분석 상세가 같은 값을 쓴다. 정렬은 반올림 전 점수 기준 그대로.
         */
        public static BigDecimal finalTotal(BigDecimal official,BigDecimal bonus) {
            return official.add(bonus).setScale(0,java.math.RoundingMode.HALF_UP);
        }
        public Score(BigDecimal official,BigDecimal bonus,int notEvaluableItemCount,BigDecimal notEvaluablePoints) {
            this(official,bonus,null,notEvaluableItemCount,notEvaluablePoints);
        }
        /** 평가 불가 항목이 없는 점수. */
        public Score(BigDecimal official,BigDecimal bonus) { this(official,bonus,null,0,BigDecimal.ZERO); }
    }
    /** 점수만 바꾼 사본(평가 불가 요약을 붙일 때). */
    public RecommendationCardResponse withScore(Score score) {
        return new RecommendationCardResponse(recommendationId,noticeId,noticeVersionId,title,organization,group,eligibilityStatus,taskFit,
            representativeReason,needsCompanyInput,needsSourceReview,representativeDeadline,jobStatus,currentValidity,dataBasis,analysisVersion,
            pendingNoticeCorrection,score,amount,eligibilitySummary,relatedProjectCount,parentNoticeId,bidClassificationNo);
    }
    /** @param satisfied 충족(SATISFIED) 조건 수, @param total 해당 없음을 뺀 자격 조건 수(0이면 판정할 자격 조건이 없음) */
    public record EligibilitySummary(int satisfied,int total) {
        public EligibilitySummary { if(satisfied<0 || total<satisfied) throw new IllegalArgumentException("Invalid eligibility summary"); }
    }
    public RecommendationCardResponse(UUID recommendationId,UUID noticeId,UUID noticeVersionId,String title,
        String organization,String group,String eligibilityStatus,String taskFit,String representativeReason,
        boolean needsCompanyInput,boolean needsSourceReview,Deadline representativeDeadline,String jobStatus,
        String currentValidity,DataBasis dataBasis,long analysisVersion,PendingNoticeCorrection pendingNoticeCorrection,Score score) {
        this(recommendationId,noticeId,noticeVersionId,title,organization,group,eligibilityStatus,taskFit,representativeReason,
            needsCompanyInput,needsSourceReview,representativeDeadline,jobStatus,currentValidity,dataBasis,analysisVersion,pendingNoticeCorrection,score,
            null,null,null);
    }
    public RecommendationCardResponse(UUID recommendationId,UUID noticeId,UUID noticeVersionId,String title,
        String organization,String group,String eligibilityStatus,String taskFit,String representativeReason,
        boolean needsCompanyInput,boolean needsSourceReview,Deadline representativeDeadline,String jobStatus,
        String currentValidity,DataBasis dataBasis,long analysisVersion,PendingNoticeCorrection pendingNoticeCorrection) {
        this(recommendationId,noticeId,noticeVersionId,title,organization,group,eligibilityStatus,taskFit,representativeReason,
            needsCompanyInput,needsSourceReview,representativeDeadline,jobStatus,currentValidity,dataBasis,analysisVersion,pendingNoticeCorrection,null);
    }
    public RecommendationCardResponse(UUID recommendationId,UUID noticeId,UUID noticeVersionId,String title,
        String organization,String group,String eligibilityStatus,String taskFit,String representativeReason,
        boolean needsCompanyInput,boolean needsSourceReview,Deadline representativeDeadline,String jobStatus,
        String currentValidity,DataBasis dataBasis,long analysisVersion) {
        this(recommendationId,noticeId,noticeVersionId,title,organization,group,eligibilityStatus,taskFit,representativeReason,
            needsCompanyInput,needsSourceReview,representativeDeadline,jobStatus,currentValidity,dataBasis,analysisVersion,null,null);
    }
}
