package a509.sai42.analysis.llm.application;
import java.util.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.config.AssessmentPromptRegistry;
import a509.sai42.analysis.llm.config.AssessmentRubricRegistry;
import static a509.sai42.analysis.llm.api.ScoringProvider.ScoringRequest;
/**
 * Stage-2 prompt: only plan items, each with its rubric instruction and the exact evidence texts allowed for it.
 * Eligibility context is sent only when the rubric policy asks for it and is marked as non-scoring information.
 */
public final class AssessmentPromptFactory {
    public static final String PROMPT_NAME="scoring-v1";
    /** 적용 문맥의 공고 날짜 키(11-16). 값은 KST 날짜를 담은 정렬된 JSON 문자열이며 scoring-v6 요청에 noticeDates 객체로 싣는다. */
    public static final String NOTICE_DATES_CONTEXT_KEY="noticeDates";
    /** 적용 문맥의 기업 규모 키(11-16). 값은 고정 프로필 규모·재무 항목을 담은 정렬된 JSON 문자열이며 scoring-v6 요청에 companyScale 객체로 싣는다. */
    public static final String COMPANY_SCALE_CONTEXT_KEY="companyScale";
    /** 적용 문맥의 사업 규모 키(11-17). 값은 공고 금액(추정가격·배정예산·부가세)을 담은 정렬된 JSON 문자열이며 scoring-v6 요청에 noticeScale 객체로 싣는다. */
    public static final String NOTICE_SCALE_CONTEXT_KEY="noticeScale";
    private static final tools.jackson.databind.json.JsonMapper JSON=new tools.jackson.databind.json.JsonMapper();
    private final AssessmentPromptRegistry prompts; private final AssessmentRubricRegistry rubrics; private final String promptName;
    public AssessmentPromptFactory(AssessmentPromptRegistry prompts,AssessmentRubricRegistry rubrics) { this(prompts,rubrics,PROMPT_NAME); }
    public AssessmentPromptFactory(AssessmentPromptRegistry prompts,AssessmentRubricRegistry rubrics,String promptName) {
        this.prompts=Objects.requireNonNull(prompts);this.rubrics=Objects.requireNonNull(rubrics);this.promptName=Objects.requireNonNull(promptName);
        if(!promptName.startsWith("scoring-")) throw new IllegalArgumentException("Not a scoring prompt");
    }
    public String promptVersion() { return promptName; }
    public ClassificationPromptFactory.Prompt create(ScoringRequest request) {
        var template=prompts.require(promptName); var plan=request.plan(); var rubric=rubrics.require(plan.rubricVersion());
        Map<String,Object> data=new LinkedHashMap<>();
        data.put("scoringRequestId",request.scoringRequestId().toString()); data.put("planId",plan.planId().toString()); data.put("planHash",plan.planHash());
        List<Map<String,Object>> official=new ArrayList<>();
        Map<UUID,ClassificationInput.OfficialCriterion> context=new HashMap<>(); request.officialContext().forEach(c->context.put(c.criterionId(),c));
        for(var item:request.modelOfficialItems()) {
            var instruction=rubric.officialRubric(item.method()).orElseThrow(()->new AssessmentFailure(AssessmentFailure.Stage.SCORING,AssessmentFailure.Kind.VALIDATION,"Plan item lacks an agreed rubric"));
            var fixed=context.get(item.criterionId());
            if(!context.isEmpty() && fixed==null) throw new AssessmentFailure(AssessmentFailure.Stage.SCORING,AssessmentFailure.Kind.VALIDATION,"Official context missing");
            var entry=item("itemRef",item.criterionId().toString(),"maxScore",item.maxScore(),"method",item.method(),"rubricId",item.rubricId(),
                "title",fixed==null?null:fixed.title(),"unit",fixed==null?null:fixed.unit(),
                "noticeEvidence",fixed==null?List.of():evidence(fixed.noticeEvidence(),request),
                "rubricInstruction",instruction.instruction(),"allowedEvidence",evidence(item.allowedEvidence(),request));
            // scoring-v6: 채택된 평가 기준 설명(detail, 채점 방식 원문 포함, 예: 실적 건수별 배점표)을 함께 보낸다.
            // v5 이전은 detail 없이 보내던 모양 그대로 둔다(정량 구간표가 없어 평가 불가가 되던 문제, 11-16)
            if(QualitativeEstimateBand.applies(promptName)) entry.put("detail",fixed==null?null:fixed.detail());
            // 정성 추정(scoring-v6): 서버가 계산한 범위를 함께 보낸다. 검증기가 같은 계산으로 응답 점수를 대조한다
            if(request.estimated(item)) QualitativeEstimateBand.of(item.maxScore()).ifPresent(band->
                entry.put("estimateBand",item("minimum",band.minimum(),"maximum",band.maximum())));
            official.add(entry);
        }
        List<Map<String,Object>> bonus=new ArrayList<>();
        for(var item:plan.bonusItems()) {
            var policy=rubric.bonusCriteria().get(item.criterionCode());
            bonus.add(item("itemRef",item.criterionCode(),"cap",item.cap(),"targetScope",item.targetScope(),"rubricId",item.rubricId(),
                "rubricInstruction",policy==null?"":policy.instruction(),"allowedEvidence",evidence(item.allowedEvidence(),request)));
        }
        data.put("officialItems",official); data.put("bonusItems",bonus);
        // scoring-v6: "공고일 기준 최근 N년" 같은 정량 기준의 기준일. 문맥에 공고 날짜가 있을 때만 싣는다
        if(QualitativeEstimateBand.applies(promptName) && request.noticeDates()!=null && !request.noticeDates().isBlank())
            data.put("noticeDates",JSON.readTree(request.noticeDates()));
        // scoring-v6(11-16): 공고 핵심 과업(목적·기술·산출물·범위)과 기업 규모는 근거가 아닌 참고 문맥이다(인용 ref 없음)
        if(QualitativeEstimateBand.applies(promptName) && !request.coreTasks().isEmpty()) {
            List<Map<String,Object>> tasks=new ArrayList<>();
            for(var task:request.coreTasks()) tasks.add(item("purpose",task.purpose(),"technology",task.technology(),"deliverables",task.deliverables(),"scope",task.scope()));
            data.put("coreTasks",tasks);
        }
        if(QualitativeEstimateBand.applies(promptName) && request.companyScale()!=null && !request.companyScale().isBlank())
            data.put("companyScale",JSON.readTree(request.companyScale()));
        // 11-17: 공고 금액. "해당 사업 규모 대비 실적 비율" 같은 기준의 분모가 원문에 따로 없을 때 쓰는 참고 문맥이다(인용 ref 없음)
        if(QualitativeEstimateBand.applies(promptName) && request.noticeScale()!=null && !request.noticeScale().isBlank())
            data.put("noticeScale",JSON.readTree(request.noticeScale()));
        if(request.includeEligibilityContext()) data.put("eligibilityContext",Map.of("summary",plan.eligibility().summary().name(),"note","Informational only; not a scoring input"));
        return new ClassificationPromptFactory.Prompt(template.text(),"### DATA\n"+CanonicalHashing.canonicalJson(data),template.name(),template.checksum(),template.responseSchemaVersion());
    }
    private static List<Map<String,Object>> evidence(List<EvidenceRef> refs,ScoringRequest request) {
        List<Map<String,Object>> out=new ArrayList<>();
        for(var ref:refs) {
            var allowed=request.evidenceTexts().get(ref);
            if(allowed==null) throw new AssessmentFailure(AssessmentFailure.Stage.SCORING,AssessmentFailure.Kind.VALIDATION,"Plan evidence has no transmitted text");
            var entry=item("ref",ref,"text",allowed.text(),"sourceType",allowed.sourceType(),"scope",allowed.scope());
            // scoring-v6: 회사 근거가 속한 실적 요약(제목·기관·기간·금액·연구 목표/요약/키워드)을 옆 칸으로 싣는다. 근거 문구는 그대로
            var record=ref.domain()==EvidenceDomain.COMPANY?request.evidenceRecords().get(ref.evidenceId()):null;
            if(record!=null) entry.put("record",record);
            out.add(entry);
        }
        return out;
    }
    private static Map<String,Object> item(Object... pairs) { Map<String,Object> map=new LinkedHashMap<>(); for(int i=0;i<pairs.length;i+=2) map.put((String)pairs[i],pairs[i+1]); return map; }
}
