package a509.sai42.analysis.taskfit.integration;
import java.math.BigDecimal;
import java.util.*;
import a509.sai42.analysis.taskfit.TaskRelevance;
import static a509.sai42.analysis.taskfit.integration.TaskMatchClient.*;
/** Validates the fixed task set and scopes evidence to the request (API 8.6 / 9.6). */
public final class TaskMatchResponseValidator {
    private static final Set<String> REASONS=Set.of("NOTICE_TEXT_AMBIGUOUS","COMPANY_INFORMATION_INSUFFICIENT","EXTRACTION_FAILED");
    public List<TaskRelevance> validate(Request request,Response response,Map<UUID,BigDecimal> weights) {
        return validate(request, response, weights, false);
    }

    /** The new 9.6 integration rejects invalid responses before any task results can be saved. */
    public List<TaskRelevance> validateForTaskMatching(Request request, Response response, Map<UUID, BigDecimal> weights) {
        return validate(request, response, weights, true);
    }

    private List<TaskRelevance> validate(Request request, Response response, Map<UUID, BigDecimal> weights,
                                         boolean strict) {
        Map<UUID,Task> tasks=new LinkedHashMap<>();
        for(var task:request.tasks()) if(tasks.put(task.id(),task)!=null) throw new IllegalArgumentException("Duplicate task");
        Set<UUID> projects=new HashSet<>(),companyEvidence=new HashSet<>();
        for(var project:request.projects()) {
            if(!projects.add(project.id())) throw new IllegalArgumentException("Duplicate project");
            companyEvidence.addAll(project.companyEvidenceIds());
        }
        if(!weights.keySet().equals(tasks.keySet())) throw new IllegalArgumentException("Missing fixed weights");
        Map<UUID,Match> matches=new HashMap<>();
        for(var match:response.matches()) {
            if(!tasks.containsKey(match.taskId())) throw new IllegalArgumentException("Unexpected task identity");
            if(matches.put(match.taskId(),match)!=null) throw new IllegalArgumentException("Duplicate task response");
        }
        // A failed/unexecuted comparison is not a normally judged NOT_COMPARABLE result.
        if(!matches.keySet().equals(tasks.keySet())) throw new IllegalArgumentException("Incomplete task response");
        List<TaskRelevance> result=new ArrayList<>();
        for(var task:tasks.values()) {
            var match=matches.get(task.id()); String invalid=null;
            if(!task.noticeEvidenceIds().containsAll(match.noticeEvidenceIds())
                || !companyEvidence.containsAll(match.companyEvidenceIds()) || !projects.containsAll(match.projectIds())) invalid="EVIDENCE_NOT_ALLOWED";
            else if(match.comparable() && (match.relevance()==null || match.nonComparableReason()!=null)
                || !match.comparable() && (match.relevance()!=null || !REASONS.contains(match.nonComparableReason()==null?"":match.nonComparableReason()))) invalid="MODEL_RESULT_INVALID";
            else if(match.comparable() && match.relevance()==TaskRelevance.Relevance.NO_EVIDENCE && !request.companyComparisonCompleted()) invalid="MODEL_RESULT_INVALID";
            else if(match.comparable() && match.relevance()!=TaskRelevance.Relevance.NO_EVIDENCE && match.companyEvidenceIds().isEmpty()) invalid="MODEL_RESULT_INVALID";
            if (strict && invalid != null) throw new IllegalArgumentException(invalid);
            // The cause scope and retry owner of extraction failures are still unresolved.
            if (strict && "EXTRACTION_FAILED".equals(match.nonComparableReason())) {
                throw new IllegalArgumentException("EXTRACTION_FAILED");
            }
            if(invalid!=null) result.add(new TaskRelevance(task.id(),false,null,invalid,weights.get(task.id()),Set.of()));
            else result.add(new TaskRelevance(task.id(),match.comparable(),match.relevance(),match.nonComparableReason(),weights.get(task.id()),match.companyEvidenceIds(),match.projectIds()));
        }
        return List.copyOf(result);
    }
}
