package a509.sai42.analysis.llm.application;
import java.math.BigDecimal;
import java.util.*;
import a509.sai42.analysis.llm.api.*;
import static a509.sai42.analysis.llm.api.AssessmentFailure.Kind;
import static a509.sai42.analysis.llm.api.AssessmentFailure.Stage;
import static a509.sai42.analysis.llm.api.ScoringResponse.*;
/**
 * Second-stage checks (5.2): exact item correspondence with the sealed plan, score ranges and precision, status/null
 * agreement, allowed evidence. Totals are recomputed here and kept apart; nothing in the summary is publishable
 * until the aggregation policy (5.3) is approved.
 */
public final class AssessmentResponseValidator {
    /** Separate official and bonus figures. publishable is always false in this version. */
    public record ScoreSummary(BigDecimal officialScore,BigDecimal officialMaxEvaluated,int officialEvaluated,int officialNotEvaluable,
                               BigDecimal bonusScore,BigDecimal bonusCap,int bonusEvaluated,int bonusNotEvaluable,boolean publishable) {}
    public record ValidatedScoring(ScoringResponse response,Map<String,ItemScore> officialScores,Map<String,ItemScore> bonusScores,ScoreSummary summary) {
        public ValidatedScoring { officialScores=Collections.unmodifiableMap(new LinkedHashMap<>(officialScores)); bonusScores=Collections.unmodifiableMap(new LinkedHashMap<>(bonusScores)); }
    }
    public ValidatedScoring validate(ScoringProvider.ScoringRequest request,ScoringResponse response) {
        var plan=request.plan();
        if(!request.scoringRequestId().equals(response.scoringRequestId())) throw reject("Scoring response identity does not match the request");
        if(!plan.planHash().equals(response.planHash())) throw reject("Scoring response refers to another plan hash");
        Map<String,ItemScore> official=new LinkedHashMap<>(),bonus=new LinkedHashMap<>();
        Map<String,BigDecimal> officialMaxima=new HashMap<>();
        Map<String,ScoringPlan.OfficialItem> officialItems=new HashMap<>();
        request.modelOfficialItems().forEach(i->{
            officialItems.put(i.criterionId().toString(),i);
            officialMaxima.put(i.criterionId().toString(),i.maxScore());
        });
        Map<String,ScoringPlan.BonusItem> bonusItems=new HashMap<>(); plan.bonusItems().forEach(i->bonusItems.put(i.criterionCode(),i));
        Map<String,ClassificationInput.OfficialCriterion> criteria=new HashMap<>();
        request.officialContext().forEach(c->criteria.put(c.criterionId().toString(),c));
        for(var score:response.officialScores()) {
            var item=officialItems.get(score.itemRef()); if(item==null) throw reject("Official score for an item outside the plan");
            if(official.put(score.itemRef(),score)!=null) throw reject("Duplicate official score");
            var band=request.estimated(item)?QualitativeEstimateBand.of(item.maxScore()).orElse(null):null;
            // scoring-v6 정량 항목: 원문이 정한 최저·미제출 구간 점수는 회사 근거 없이 줄 수 있다(11-16 후한 채점).
            // 회사 근거가 없어 평가 불가로 계획된 항목(sourceBandOnly)만이고, 점수는 원문 채점 방식(detail)에 적힌 값 중 하나여야 한다.
            // 회사 근거가 있는 평가 가능 정량 항목은 기존처럼 양수 점수에 근거가 있어야 한다
            boolean sourceBand=band==null && request.sourceBandOnly(item);
            check(score,item.maxScore(),item.allowedEvidence(),band,sourceBand);
            // 근거 없는 양수 점수(정성 최저점·정량 원문 구간): 그 기준의 공고 근거를 붙인다(양수 점수는 근거를 가진다)
            boolean unsupported=score.status()==EvaluationStatus.EVALUATED && score.evidence().isEmpty() && score.score().signum()>0;
            if(band!=null && unsupported)
                official.put(score.itemRef(),estimateFloor(request,criteria.get(score.itemRef()),band,score.reason()));
            else if(sourceBand && unsupported)
                official.put(score.itemRef(),withNoticeEvidence(request,criteria.get(score.itemRef()),score));
        }
        if(!official.keySet().equals(officialItems.keySet())) throw reject("Every scorable official item needs exactly one score");
        for(var score:response.bonusScores()) {
            var item=bonusItems.get(score.itemRef()); if(item==null) throw reject("Bonus score for an item outside the plan");
            if(bonus.put(score.itemRef(),score)!=null) throw reject("Duplicate bonus score");
            check(score,item.cap(),item.allowedEvidence());
        }
        if(!bonus.keySet().equals(bonusItems.keySet())) throw reject("Every bonus item needs exactly one score");
        if(request.scoringPolicy()!=null) {
            request.scoringPolicy().validate(request.officialContext());
            Set<String> sourceReview=new HashSet<>();
            plan.deferredItems().stream().filter(d->d.kind()==ScoringPlan.DeferredKind.OFFICIAL&&d.reason().startsWith("SOURCE_REVIEW_REQUIRED:"))
                .forEach(d->sourceReview.add(d.itemRef()));
            for(var criterion:request.officialContext()) {
                var rule=request.scoringPolicy().criteria().get(criterion.criterionId());
                if(rule==null) continue;
                String id=criterion.criterionId().toString();
                officialMaxima.put(id,criterion.maxScore());
                if(sourceReview.contains(id)) {
                    if(official.containsKey(id))throw reject("Source-conflicted criterion received a score");
                    official.put(id,new ItemScore(id,EvaluationStatus.NOT_EVALUABLE,null,"SOURCE_REVIEW_REQUIRED",List.of()));continue;
                }
                if(official.containsKey(id)) continue;
                // 정성 추정(scoring-v6): 모델에 보내지 않은 정성 항목(관련 회사 근거 없음)은 서버가 범위 최저점(배점의 65%)을 준다
                var band=request.qualitativeEstimate() && rule.kind()==OfficialScoringPolicy.Kind.QUALITATIVE && rule.minimumScore()==null
                    && !criterion.noticeEvidence().isEmpty() ? QualitativeEstimateBand.of(criterion.maxScore()).orElse(null) : null;
                if(band!=null) { official.put(id,estimateFloor(request,criterion,band,ESTIMATE_FLOOR_REASON)); continue; }
                var floor=rule.minimumScore();
                if(floor!=null && criterion.noticeEvidence().stream().anyMatch(ref ->
                    ref.domain()!=EvidenceDomain.NOTICE || !request.evidenceTexts().containsKey(ref))) {
                    throw reject("Qualitative floor cites evidence outside the fixed notice");
                }
                official.put(id,floor==null
                    ? new ItemScore(id,EvaluationStatus.NOT_EVALUABLE,null,"No validated score for this criterion",List.of())
                    : new ItemScore(id,EvaluationStatus.EVALUATED,floor,"Approved qualitative minimum",criterion.noticeEvidence()));
            }
        }
        checkSummary(request,response);
        BigDecimal officialScore=BigDecimal.ZERO,officialMax=BigDecimal.ZERO,bonusScore=BigDecimal.ZERO,bonusCap=BigDecimal.ZERO; int oe=0,on=0,be=0,bn=0;
        for(var entry:official.entrySet()) { if(entry.getValue().status()==EvaluationStatus.EVALUATED) { oe++; officialScore=officialScore.add(entry.getValue().score()); officialMax=officialMax.add(officialMaxima.get(entry.getKey())); } else on++; }
        for(var entry:bonus.entrySet()) { if(entry.getValue().status()==EvaluationStatus.EVALUATED) { be++; bonusScore=bonusScore.add(entry.getValue().score()); bonusCap=bonusCap.add(bonusItems.get(entry.getKey()).cap()); } else bn++; }
        return new ValidatedScoring(response,official,bonus,new ScoreSummary(officialScore,officialMax,oe,on,bonusScore,bonusCap,be,bn,false));
    }
    /**
     * 추천 이유(scoring-response-v2): 한 문장, 길이 제한, 숫자 없음(점수·비율·순위를 문장에 싣지 못하게 함), 근거는 1~3개이고
     * 모두 이 응답에서 양수 점수를 받은 항목이 인용한 기업 근거여야 한다. 어긋나면 응답 전체를 거절한다.
     */
    private static void checkSummary(ScoringProvider.ScoringRequest request,ScoringResponse response) {
        var summary=response.recommendationSummary();
        if(summary==null) return;
        String text=summary.text();
        if(!text.equals(text.strip()) || text.length()>ScoringResponse.SUMMARY_MAX_LENGTH || text.lines().count()!=1)
            throw reject("Recommendation summary must be one trimmed sentence within the length limit");
        if(text.chars().anyMatch(c->c=='%' || c=='％') || SCORE_WORDS.matcher(text).find())
            throw reject("Recommendation summary must not state scores, ratios or ranks");
        if(summary.evidence().isEmpty() || summary.evidence().size()>3) throw reject("Recommendation summary needs one to three evidence refs");
        Set<EvidenceRef> cited=new HashSet<>();
        // 정성 비율 경로: 양수 비율(ratioPercent > 0) 대조는 QualitativeRatioContract.parse가 원문 비율로 이미 했다. 반올림 점수는
        // 0.00이 될 수 있으므로(배점 0.01 × 25%) 여기서는 평가된 항목이 인용한 근거인지만 본다. 점수 방식은 그대로 양수 점수 기준.
        for(var list:List.of(response.officialScores(),response.bonusScores())) for(var score:list)
            if(score.status()==EvaluationStatus.EVALUATED && score.score()!=null && (request.qualitativeRatio() || score.score().signum()>0))
                cited.addAll(score.evidence());
        for(var ref:summary.evidence())
            if(ref.domain()!=EvidenceDomain.COMPANY || !cited.contains(ref)) throw reject("Recommendation summary cites evidence no positively scored item used");
    }
    /** 점수·등급·순위·낙찰 표현. 연도 같은 숫자는 허용한다. */
    private static final java.util.regex.Pattern SCORE_WORDS=java.util.regex.Pattern.compile("\\d+(\\.\\d+)?\\s*점|만점|순위|\\d+\\s*위|등급|낙찰|확률|보장");
    static final String ESTIMATE_FLOOR_REASON="제출 전 추정: 평가 가능한 회사 근거가 없어 최저점(배점의 65%)을 적용";
    /** 정성 추정 최저점(서버 부여 또는 근거 없는 모델 최저점). 근거는 그 기준의 고정 공고 근거이며 이번 입력에 실린 것이어야 한다. */
    private static ItemScore estimateFloor(ScoringProvider.ScoringRequest request,ClassificationInput.OfficialCriterion criterion,
                                           QualitativeEstimateBand band,String reason) {
        if(criterion==null || criterion.noticeEvidence().isEmpty() || criterion.noticeEvidence().stream().anyMatch(ref ->
            ref.domain()!=EvidenceDomain.NOTICE || !request.evidenceTexts().containsKey(ref)))
            throw reject("Qualitative estimate floor needs notice evidence from the fixed input");
        String id=criterion.criterionId().toString();
        return new ItemScore(id,EvaluationStatus.EVALUATED,band.minimum(),reason==null||reason.isBlank()?ESTIMATE_FLOOR_REASON:reason,criterion.noticeEvidence());
    }
    /** 정량 원문 구간 점수(근거 없음)에 그 기준의 고정 공고 근거를 붙인다. 점수·사유는 모델 값 그대로. */
    private static ItemScore withNoticeEvidence(ScoringProvider.ScoringRequest request,ClassificationInput.OfficialCriterion criterion,ItemScore score) {
        if(criterion==null || criterion.noticeEvidence().isEmpty() || criterion.noticeEvidence().stream().anyMatch(ref ->
            ref.domain()!=EvidenceDomain.NOTICE || !request.evidenceTexts().containsKey(ref)))
            throw reject("Quantitative source band without company evidence needs notice evidence from the fixed input");
        if(!sourceBandValue(criterion.detail(),score.score()))
            throw reject("Quantitative score without company evidence must be one of the source band values");
        return new ItemScore(score.itemRef(),score.status(),score.score(),score.reason(),criterion.noticeEvidence());
    }
    private static final java.util.regex.Pattern SOURCE_NUMBER=java.util.regex.Pattern.compile("\\d+(?:\\.\\d+)?");
    /** 점수가 원문 채점 방식(detail)에 적힌 숫자 중 하나인지(구간 점수 대조). 설명이 없으면 대조할 구간이 없으므로 거짓. */
    static boolean sourceBandValue(String detail,BigDecimal score) {
        if(detail==null || score==null) return false;
        var numbers=SOURCE_NUMBER.matcher(detail);
        while(numbers.find()) if(new BigDecimal(numbers.group()).compareTo(score)==0) return true;
        return false;
    }
    private static void check(ItemScore score,BigDecimal upperBound,List<EvidenceRef> allowed) { check(score,upperBound,allowed,null,false); }
    /**
     * @param band       정성 추정 항목이면 범위(점수는 범위 안, 근거 없는 점수는 최저점만), 아니면 null
     * @param sourceBand scoring-v6에서 회사 근거 없이 평가 불가로 계획된 정량 항목이면 참: 원문 구간 점수를 근거 없이 허용한다(구간 값 대조는 호출자가 한다)
     */
    private static void check(ItemScore score,BigDecimal upperBound,List<EvidenceRef> allowed,QualitativeEstimateBand band,boolean sourceBand) {
        boolean evaluated=score.status()==EvaluationStatus.EVALUATED;
        if(evaluated!=(score.score()!=null)) throw reject("Score presence must match the evaluation status");
        if(!evaluated && (score.reason()==null || score.reason().isBlank())) throw reject("NOT_EVALUABLE requires a reason");
        if(!allowed.containsAll(score.evidence())) throw reject("Score cites evidence outside the item's allowed set");
        if(evaluated) {
            if(score.score().signum()<0 || score.score().compareTo(upperBound)>0) throw reject("Score outside [0, upper bound]");
            if(score.score().stripTrailingZeros().scale()>2) throw reject("Score precision beyond two decimals");
            if(band!=null && !band.contains(score.score())) throw reject("Qualitative estimate outside its band");
            if(score.score().signum()>0 && score.evidence().isEmpty() && !sourceBand && (band==null || !band.isMinimum(score.score())))
                throw reject("Positive score without evidence");
        }
    }
    private static AssessmentFailure reject(String message) { return new AssessmentFailure(Stage.SCORING,Kind.VALIDATION,message); }
}
