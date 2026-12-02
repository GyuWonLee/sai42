package a509.sai42.analysis.taskfit;
import java.math.BigDecimal;
import java.util.*;
/**
 * No model score or reranker score can be supplied to the calculation boundary.
 * {@code projectIds}: 9.6이 이 과업과 연결한 회사 실적 ID(요청 {@code projects[].id} 안, 검증기가 확인). 8.1 유사 실적 건수(FE 11-11 요청)에 쓴다.
 */
public record TaskRelevance(UUID taskId, boolean comparable, Relevance relevance, String nonComparableReason,
                            BigDecimal weight, Set<UUID> companyEvidenceIds, Set<UUID> projectIds) {
    public enum Relevance { DIRECT, PARTIAL, INDIRECT, NO_EVIDENCE }
    public TaskRelevance {
        Objects.requireNonNull(taskId); companyEvidenceIds=Set.copyOf(companyEvidenceIds);
        projectIds=projectIds==null?Set.of():Set.copyOf(projectIds);
        if(weight==null || weight.signum()<0) throw new IllegalArgumentException("Missing/negative fixed weight");
        if(comparable && (relevance==null || nonComparableReason!=null)
            || !comparable && (relevance!=null || nonComparableReason==null || nonComparableReason.isBlank()))
            throw new IllegalArgumentException("Comparability and relevance disagree");
        if(comparable && relevance!=Relevance.NO_EVIDENCE && companyEvidenceIds.isEmpty())
            throw new IllegalArgumentException("Positive relevance requires company evidence");
    }
    public TaskRelevance(UUID taskId, boolean comparable, Relevance relevance, String nonComparableReason,
                         BigDecimal weight, Set<UUID> companyEvidenceIds) {
        this(taskId,comparable,relevance,nonComparableReason,weight,companyEvidenceIds,Set.of());
    }
}
