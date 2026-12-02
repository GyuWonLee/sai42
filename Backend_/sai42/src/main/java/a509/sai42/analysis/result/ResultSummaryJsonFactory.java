package a509.sai42.analysis.result;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;
/** Closed result_summary_json v1. Generic ref:null publication stays disabled until proof validation exists. */
public final class ResultSummaryJsonFactory {
    public enum RefType { ELIGIBILITY_RESULT, REQUIREMENT_RESULT, EVALUATION_PREPARATION_RESULT }
    public record Ref(RefType type,UUID id) { public Ref { Objects.requireNonNull(type);Objects.requireNonNull(id); } }
    public record Phrase(String code,String text,Ref ref) {
        public Phrase { if(code==null || !code.matches("[A-Z][A-Z0-9_]{1,63}") || text==null || text.isBlank() || ref==null) throw new IllegalArgumentException(); }
    }
    public String create(List<Phrase> reasons,List<Phrase> strengths,List<Phrase> actions,Map<String,Object> sorting,
        boolean companyInput,boolean sourceReview,Map<UUID,RefType> resultIds) {
        return create(reasons,strengths,actions,sorting,companyInput,sourceReview,resultIds,null);
    }
    /** @param inputLimit 9.6 요청 크기 처리 기록(선택 키 task_match_input, V202611122300_03). 줄이지 않았으면 null */
    public String create(List<Phrase> reasons,List<Phrase> strengths,List<Phrase> actions,Map<String,Object> sorting,
        boolean companyInput,boolean sourceReview,Map<UUID,RefType> resultIds,
        a509.sai42.analysis.taskfit.TaskFitAssessmentStage.InputLimit inputLimit) {
        if(!sorting.keySet().equals(Set.of("task_fit_score","eligibility_confirmation_ratio","effective_deadline_at")))
            throw new IllegalArgumentException("Unexpected sorting schema");
        Map<String,Object> root=new LinkedHashMap<>(); root.put("schema_version",1);
        root.put("reasons",phrases(reasons,resultIds)); root.put("company_strengths",phrases(strengths,resultIds));
        root.put("required_actions",phrases(actions,resultIds)); root.put("sorting_basis",sorting);
        root.put("flags",Map.of("needs_company_input",companyInput,"needs_source_review",sourceReview));
        if(inputLimit!=null) {
            Map<String,Object> limit=new LinkedHashMap<>();
            limit.put("rule_version",inputLimit.ruleVersion()); limit.put("total_projects",inputLimit.totalProjects());
            limit.put("sent_projects",inputLimit.sentProjects()); limit.put("shortened_projects",inputLimit.shortenedProjects());
            root.put("task_match_input",limit);
        }
        return new JsonMapper().writeValueAsString(root);
    }
    private List<Map<String,Object>> phrases(List<Phrase> values,Map<UUID,RefType> resultIds) {
        return values.stream().map(p->{
            if(resultIds.get(p.ref().id())!=p.ref().type()) throw new IllegalArgumentException("Result reference outside analysis/type");
            return Map.<String,Object>of("code",p.code(),"text",p.text(),"ref",Map.of("type",p.ref().type().name(),"id",p.ref().id().toString()));
        }).toList();
    }
}
