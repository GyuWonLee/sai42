package a509.sai42.analysis.service;

import java.util.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import a509.sai42.analysis.api.AnalysisDetailResult;
import a509.sai42.analysis.api.AnalysisNoticeSource.DetailMetadata;
import a509.sai42.analysis.model.AnalysisReadModel;
import a509.sai42.analysis.repository.AnalysisQueryRepository;
import a509.sai42.common.domain.DataBasis;

/** Whitelists response fields and never serializes fixed inputs, model output, or raw citations. */
@Component
public class AnalysisResponseAssembler {
    private final JsonMapper json;
    public AnalysisResponseAssembler(JsonMapper json) { this.json=json; }

    public List<Map<String,Object>> phrases(String summary, String field, Set<UUID> readable) {
        return phrases(summary,field,readable,false);
    }
    public List<Map<String,Object>> phrases(String summary, String field, Set<UUID> readable, boolean genericReasons) {
        if (summary==null) return List.of();
        try {
            List<Map<String,Object>> result=new ArrayList<>();
            for (var item : json.readTree(summary).path(field)) {
                var ref=item.path("ref");
                if(genericReasons && "reasons".equals(field) && ref.isNull() && item.path("code").isString()
                    && item.path("text").isString() && AnalysisReasonCatalog.allows(
                        item.path("code").asString(),item.path("text").asString())) {
                    Map<String,Object> generic=new LinkedHashMap<>();
                    generic.put("code",item.path("code").asString());
                    generic.put("text",item.path("text").asString()); generic.put("ref",null);
                    result.add(Collections.unmodifiableMap(generic));
                    continue;
                }
                if(!ref.isObject() || !ref.path("id").isString()) continue;
                if(!Set.of("ELIGIBILITY_RESULT","REQUIREMENT_RESULT","EVALUATION_PREPARATION_RESULT")
                    .contains(ref.path("type").asString())) continue;
                UUID id=UUID.fromString(ref.path("id").asString());
                if(!readable.contains(id) || !item.path("code").isString() || !item.path("text").isString()) continue;
                result.add(Map.of("code",item.path("code").asString(),"text",item.path("text").asString(),
                    "ref",Map.of("type",ref.path("type").asString(),"id",id)));
            }
            return List.copyOf(result);
        } catch (RuntimeException ex) { return List.of(); }
    }
    public Object value(String raw) { return raw==null?null:json.readValue(raw,Object.class); }
    /**
     * 공고 항목 표시 정보(FE 11-10 요청 1·3번). BE2 포트가 지금 주는 채택 항목에서 ID로 찾는다. 찾지 못하면 이름 없이 내보낸다.
     * @param taskTitles 011 과업 ID → 과업 이름(목적)
     * @param criteria   012 평가 항목 ID → 이름·배점
     */
    /** 실적 근거가 있는 과업 관련도. */
    private static final Set<String> EVIDENCED=Set.of("DIRECT","PARTIAL","INDIRECT");
    public record ItemLabels(Map<UUID,String> taskTitles, Map<UUID,Criterion> criteria) {
        public static final ItemLabels NONE=new ItemLabels(Map.of(),Map.of());
        public record Criterion(String title, java.math.BigDecimal points, String unit, UUID parentId, boolean leaf) {}
    }
    public AnalysisDetailResult assemble(AnalysisReadModel a, DataBasis basis, DetailMetadata source,
        List<AnalysisQueryRepository.Condition> conditions, List<AnalysisQueryRepository.Task> tasks,
        List<AnalysisQueryRepository.Evaluation> evaluations, Set<UUID> readable) {
        return assemble(a,basis,source,conditions,tasks,evaluations,readable,ItemLabels.NONE,Map.of());
    }
    /**
     * @param labels          과업·평가 항목의 이름과 배점
     * @param companyEvidence 결과 ID → 회사 근거의 출처와 기준일. 읽을 수 있는 결과에만 있다
     */
    public AnalysisDetailResult assemble(AnalysisReadModel a, DataBasis basis, DetailMetadata source,
        List<AnalysisQueryRepository.Condition> conditions, List<AnalysisQueryRepository.Task> tasks,
        List<AnalysisQueryRepository.Evaluation> evaluations, Set<UUID> readable, ItemLabels labels,
        Map<UUID,List<Object>> companyEvidence) {
        Map<String,Object> recommendation=new LinkedHashMap<>();
        recommendation.put("group",a.group()); recommendation.put("eligibilityStatus",a.eligibility());
        recommendation.put("taskFit",a.taskFit());
        Map<String,Object> coverage=new LinkedHashMap<>();
        coverage.put("comparableTaskCount",a.comparableCount()); coverage.put("totalTaskCount",a.totalCount());
        // "핵심 과업 n개 중 m개 실적 근거 있음 · k개 비교 불가". m = 근거 있는 과업(DIRECT·PARTIAL·INDIRECT)
        coverage.put("evidencedTaskCount",tasks.stream().filter(t->t.comparable() && EVIDENCED.contains(t.relevance())).count());
        coverage.put("nonComparableTaskCount",tasks.stream().filter(t->!t.comparable()).count());
        coverage.put("ratio",a.totalCount()==null || a.totalCount()==0 || a.comparableCount()==null ? null
            : java.math.BigDecimal.valueOf(a.comparableCount()).divide(
                java.math.BigDecimal.valueOf(a.totalCount()),4,java.math.RoundingMode.HALF_UP));
        // 9.6 요청 크기 처리(task-match-input-budget-v1): 실적 설명을 줄였거나 실적 일부를 빼고 비교했으면 안내한다. 줄이지 않았으면 null
        coverage.put("inputLimit",inputLimit(a.summaryJson()));
        recommendation.put("taskFitCoverage",coverage);
        // FE 11-10 요청 5번: 점수는 8.1 추천 목록과 같은 값, 추천 이유는 채택된 채점 결과의 한 문장.
        // 추천 이유는 기업 근거에서 나온 문장이라 평가 항목 근거를 모두 읽을 수 있을 때만 준다.
        Map<String,Object> score=null;
        if(a.officialScore()!=null) {
            var bonus=a.bonusScore()==null?java.math.BigDecimal.ZERO:a.bonusScore();
            score=new LinkedHashMap<>(); score.put("official",a.officialScore()); score.put("bonus",bonus); score.put("total",a509.sai42.recommendation.dto.response.RecommendationCardResponse.Score.finalTotal(a.officialScore(),bonus));
            // 점수 옆 "평가 불가 N개 항목(M점) 제외". 배점은 분석이 고정한 항목 배점, 하나라도 모르면 null
            List<UUID> notEvaluable=evaluations.stream().filter(e->FixedCriterionPoints.NOT_EVALUABLE.equals(e.reason()))
                .map(AnalysisQueryRepository.Evaluation::criterionId).toList();
            Map<UUID,java.math.BigDecimal> points=new HashMap<>();
            labels.criteria().forEach((id,c)->{ if(c.points()!=null) points.put(id,c.points()); });
            score.put("notEvaluableItemCount",notEvaluable.size());
            score.put("notEvaluablePoints",FixedCriterionPoints.sum(notEvaluable,points));
            // 11-17: 정성 추정 범위(scoring-v6)로 낸 점수나 원문 구간 값만으로 받은 양수 점수가 들어 있으면 제출 전 추정으로 표시한다
            boolean estimate=estimateScore(a,evaluations);
            score.put("estimated",estimate);
            score.put("estimateNotice",estimate?ESTIMATE_NOTICE:null);
            // 11-17: 자격 정보 필요(판정 불가)여도 채점한 분석은 점수 옆에 "자격 확인 필요"를 함께 보인다
            boolean eligibilityPending="COMPANY_INFO_REQUIRED".equals(a.eligibility());
            score.put("eligibilityPending",eligibilityPending);
            score.put("eligibilityNotice",eligibilityPending?ELIGIBILITY_PENDING_NOTICE:null);
        }
        recommendation.put("score",score);
        recommendation.put("reason",evaluations.stream().allMatch(e->readable.contains(e.resultId()))?a.recommendationReason():null);
        recommendation.put("representativeReferenceDate",source.representativeReferenceDate());
        List<AnalysisDetailResult.EligibilityCondition> items=new ArrayList<>();
        // 공고 조건 순서(BE2 detail() 순서: 현재 채택 R 행 먼저)를 따른다. 공고 쪽에 없는 조건은 아래에서 오류, 같은 위치는 기존 순서 유지
        Map<UUID,Integer> position=new java.util.HashMap<>();
        for(UUID ruleId:source.conditions().keySet()) position.putIfAbsent(ruleId,position.size());
        var ordered=new ArrayList<>(conditions);
        ordered.sort(java.util.Comparator.comparingInt(c->position.getOrDefault(c.ruleId(),Integer.MAX_VALUE)));
        // 11-14(BE2 공유): 묶음(LOGICAL) 판정도 102에 한 줄로 남는다. 조건 줄로 내보내지 않고 묶음 목록으로 따로 준다.
        // 연산자는 010 값 그대로(AND·OR·NOT·UNKNOWN), 잎 조건은 parentRuleId로 묶음에 붙는다
        List<AnalysisDetailResult.EligibilityGroup> groups=new ArrayList<>();
        for(var c:ordered) {
            if(c.group()) {
                groups.add(new AnalysisDetailResult.EligibilityGroup(c.ruleId(),c.parentRuleId(),c.logicalOperator(),
                    c.notApplicable(),c.notApplicable()?null:c.status()));
                continue;
            }
            var metadata=source.conditions().get(c.ruleId());
            if(metadata==null) throw new a509.sai42.common.exception.BusinessException(
                a509.sai42.common.exception.CommonErrorCode.INTERNAL_SERVER_ERROR);
            boolean canRead=readable.contains(c.resultId());
            // 11-15: 비교 정보가 없거나 필수가 아니어서 판정에서 뺀 잎(해당 없음으로 저장)은 "해당 없음"이 아니라 원문 확인 줄로 보이고 referenceOnly로 구분한다(사유는 그 이유)
            boolean reference=c.referenceOnly(), notApplicable=c.notApplicable() && !reference;
            String status=reference?"SOURCE_REVIEW_REQUIRED":c.status();
            String reason=reference?c.exclusionReason():c.reason();
            items.add(new AnalysisDetailResult.EligibilityCondition(c.ruleId(),metadata.category(),metadata.requirement(),
                c.notApplicable()?null:value(c.requiredJson()),!c.notApplicable() && canRead?value(c.companyJson()):null,
                notApplicable,status,c.notApplicable()?null:c.referenceDate(),c.notApplicable()?null:metadata.referenceDateType(),
                canRead?reason:null,
                notApplicable || !metadata.noticeEvidenceReadable()?null:metadata.noticeEvidence(),
                canRead?companyEvidence.getOrDefault(c.resultId(),List.of()):List.of(),
                suggestedAction(c, basis, metadata.category()),c.parentRuleId(),reference));
        }
        List<Map<String,Object>> taskItems=new ArrayList<>(),evaluationItems=new ArrayList<>();
        for(var t:tasks) {
            // 원문 구분선·표 항목 이름·목차 번호 줄이 과업으로 채택된 행은 표에서만 뺀다. 위 coverage 숫자는 전체 과업 기준 그대로다
            if(a509.sai42.notice.query.NoticeDisplayText.placeholder(labels.taskTitles().get(t.requirementId()))) continue;
            Map<String,Object> item=new LinkedHashMap<>(); item.put("requirementId",t.requirementId());
            item.put("title",labels.taskTitles().get(t.requirementId()));
            // 저장된 사유(모델 문장일 수 있음)는 내보내지 않는다. 판정 상태에 대응하는 정해진 문구만 준다.
            item.put("relevance",t.relevance());
            // 정상 비교 불가(V202611121600_03): 관련도는 null이고 사유 코드와 정해진 안내 문구를 준다(0점이 아님)
            item.put("comparable",t.comparable()); item.put("nonComparableReason",t.comparable()?null:t.nonComparableReason());
            item.put("reason",t.comparable()?AnalysisReasonCatalog.taskPhrase(t.relevance()):AnalysisReasonCatalog.phrase(t.nonComparableReason()));
            item.put("companyEvidence",readable.contains(t.resultId())?companyEvidence.getOrDefault(t.resultId(),List.of()):List.of());
            taskItems.add(item);
        }
        for(var e:evaluations) {
            Map<String,Object> item=new LinkedHashMap<>(); item.put("evaluationCriterionId",e.criterionId());
            var label=labels.criteria().get(e.criterionId());
            item.put("title",label==null?null:label.title()); item.put("points",label==null?null:label.points());
            item.put("unit",label==null?null:label.unit()); item.put("parentCriterionId",label==null?null:label.parentId());
            item.put("leaf",label==null?null:label.leaf());
            var evaluationEvidence=readable.contains(e.resultId())?companyEvidence.getOrDefault(e.resultId(),List.of()):List.<Object>of();
            // 11-17: "근거 있음"인데 무엇이 근거인지 보이지 않아, 정해진 문구 뒤에 근거 이름(특허명·과제명)을 붙인다(모델 문장은 여전히 내보내지 않는다)
            item.put("preparationStatus",e.status()); item.put("reason",withEvidenceNames(AnalysisReasonCatalog.evaluationPhrase(e.status()),evaluationEvidence));
            // 11-17: 제출 전 추정 점수인 항목(정성 추정 범위·원문 구간 양수 점수)
            boolean estimatedItem=a509.sai42.analysis.result.AnalysisResultPersistence.estimateReason(e.reason());
            item.put("estimated",estimatedItem);
            item.put("estimateNotice",estimatedItem?ESTIMATE_NOTICE:null);
            item.put("companyEvidence",evaluationEvidence);
            evaluationItems.add(item);
        }
        return new AnalysisDetailResult(a.noticeId(),a.analysisId(),a.jobStatus(),a.validity(),null,null,basis,recommendation,
            phrases(a.summaryJson(),"reasons",readable,true),items,phrases(a.summaryJson(),"company_strengths",readable),
            phrases(a.summaryJson(),"required_actions",readable),taskItems,evaluationItems,source.submissionItems(),
            a.noticeVersionId(),a.profileVersion(),a.analysisVersion(),a.analyzedAt(),null).withEligibilityGroups(groups);
    }

    /** 8.2 제출 전 추정 표시 문구(11-17). 공식 심사점수가 아님을 밝힌다. */
    public static final String ESTIMATE_NOTICE="제출 전 추정(배점의 65~90%, 공식 심사점수 아님)";
    /** 자격 정보 필요인데 채점한 분석(11-17)의 점수 표시 문구. 참가 자격은 회사 정보를 보완해야 확정된다. */
    public static final String ELIGIBILITY_PENDING_NOTICE="자격 확인 필요(회사 정보가 없어 참가 자격 판정 전, 점수는 자격 충족을 가정한 추정)";

    /**
     * 점수가 제출 전 추정인지(11-17). 항목 사유가 추정 점수이거나(새 분석), 채점 프롬프트가 정성 추정 범위를 쓰는 버전이면
     * (사유 코드 도입 전에 게시된 scoring-v6 분석) 추정이다.
     */
    static boolean estimateScore(AnalysisReadModel a,List<AnalysisQueryRepository.Evaluation> evaluations) {
        return evaluations.stream().anyMatch(e->a509.sai42.analysis.result.AnalysisResultPersistence.estimateReason(e.reason()))
            || a509.sai42.analysis.llm.api.QualitativeEstimateBand.applies(a.scoringPromptVersion());
    }

    /**
     * 101 result_summary_json.task_match_input → 8.2 안내. 실적을 뺐으면 PROJECTS_EXCLUDED(설명 축약도 함께일 수 있음),
     * 설명만 줄였으면 DESCRIPTION_SHORTENED. 정해진 문구만 준다.
     */
    Map<String,Object> inputLimit(String summary) {
        if(summary==null) return null;
        var node=json.readTree(summary).path("task_match_input");
        if(!node.isObject()) return null;
        int total=node.path("total_projects").asInt(), sent=node.path("sent_projects").asInt(), shortened=node.path("shortened_projects").asInt();
        boolean excluded=sent<total;
        Map<String,Object> limit=new LinkedHashMap<>();
        limit.put("type",excluded?"PROJECTS_EXCLUDED":"DESCRIPTION_SHORTENED");
        limit.put("totalProjectCount",total); limit.put("sentProjectCount",sent); limit.put("shortenedProjectCount",shortened);
        limit.put("message",excluded
            ? "실적이 많아 최근 실적 "+sent+"건만 비교했습니다(전체 "+total+"건)."
            : "실적이 많아 실적 설명 일부를 줄여 비교했습니다.");
        return limit;
    }

    private static Map<String,String> suggestedAction(AnalysisQueryRepository.Condition condition, DataBasis basis, String category) {
        if (condition.notApplicable()) return null;
        if (basis == DataBasis.PUBLIC_ONLY) return Map.of("type", "VERIFY_AFFILIATION");
        if (!"COMPANY_INFO_REQUIRED".equals(condition.status()) || category == null) return null;
        // 11-15: 충족·해당 없음 묶음 아래 줄은 채워도 자격 요약이 바뀌지 않아 입력을 권하지 않는다(필요 정보 API와 같은 기준)
        if (condition.ancestorSettled()) return null;
        // 회사 단위 필요 정보 API(§14)와 같은 해석기. 자동 추출 문서는 실적·인증뿐이라 매출은 문서 종류가 없다(키는 있고 값은 null)
        return RequiredInformationActionResolver.byCategory(category)
            .map(RequiredInformationActionResolver.Action::suggestedAction).orElse(null);
    }
    /** 정해진 문구 뒤에 근거 이름을 붙인다(최대 3개, 나머지는 "외 n건"). 이름 있는 근거가 없으면 문구 그대로. */
    static String withEvidenceNames(String phrase,List<Object> evidence) {
        if(phrase==null || evidence==null || evidence.isEmpty()) return phrase;
        List<String> names=new ArrayList<>();
        for(Object o:evidence) if(o instanceof Map<?,?> m && m.get("name") instanceof String n && !n.isBlank() && !names.contains(n)) names.add(n);
        if(names.isEmpty()) return phrase;
        String shown=String.join(", ",names.subList(0,Math.min(3,names.size())));
        return phrase+" 근거: "+shown+(names.size()>3?" 외 "+(names.size()-3)+"건":"");
    }
}
