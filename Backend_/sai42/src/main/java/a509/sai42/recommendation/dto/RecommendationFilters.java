package a509.sai42.recommendation.dto;
import java.util.*;
import a509.sai42.recommendation.service.RecommendationRankingPolicy;
public record RecommendationFilters(Set<String> groups,Set<String> jobStatuses,Set<String> validities) {
    public RecommendationFilters {
        groups=normalize(groups,Set.of("PRIORITY_REVIEW","FIT_REVIEW","CHECK_BEFORE_REVIEW","ENRICHMENT_REQUIRED","EXCLUDED_ELIGIBILITY","EXCLUDED_TASK_FIT"));
        jobStatuses=normalize(jobStatuses,Set.of("NOT_REQUESTED","QUEUED","PROCESSING","SUCCEEDED","FAILED","CANCELLED"));
        validities=normalize(validities,Set.of("CURRENT","REVIEW_REQUIRED","INVALIDATED","NO_RESULT"));
    }
    private static Set<String> normalize(Set<String> values,Set<String> allowed) {
        if(values==null) return Set.of();
        values=Set.copyOf(values); if(!allowed.containsAll(values)) throw new IllegalArgumentException("Unknown filter"); return values;
    }
    public List<String> visibleGroups() { return RecommendationRankingPolicy.GROUPS.stream().filter(g->groups.isEmpty() || groups.contains(g)).toList(); }
    public boolean includesPublished() { return (jobStatuses.isEmpty() || jobStatuses.contains("SUCCEEDED"))
        && (validities.isEmpty() || validities.contains("CURRENT") || validities.contains("REVIEW_REQUIRED")); }
    public String key() { return sorted(groups)+";"+sorted(jobStatuses)+";"+sorted(validities); }
    private String sorted(Set<String> set) { return String.join(",",new TreeSet<>(set)); }
}
