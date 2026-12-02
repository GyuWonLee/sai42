package a509.sai42.analysis.taskfit.integration;
import java.util.*;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.analysis.taskfit.TaskRelevance.Relevance;
/** Consumer port for API 9.6; no production HTTP implementation until AI supplies this API. */
public interface TaskMatchClient {
    Response match(Request request);
    /**
     * 9.6 과업 근거 출처(task-match-1.2, AI 11-10). {@code ADOPTED_013}: BE2 채택 013 DIRECT·EQUIVALENT → 승인 009.
     * {@code EXTRACTION_CITATION}: BE2가 정상 응답으로 "채택에 013 없음"을 확인한 경우에만, 보관된 1단계 추출 응답에서 그 과업에 대응된 승인 009.
     */
    enum EvidenceSource { ADOPTED_013, EXTRACTION_CITATION }
    /** 대체 사유 코드(task-match-1.2). 비대체 요청은 null이다. */
    String FALLBACK_ADOPTION_HAS_NO_013 = "ADOPTION_HAS_NO_013";
    record Task(UUID id,String text,Set<UUID> noticeEvidenceIds,EvidenceSource evidenceSource) {
        public Task { Objects.requireNonNull(id); Objects.requireNonNull(text); Objects.requireNonNull(evidenceSource);
            noticeEvidenceIds=Set.copyOf(noticeEvidenceIds); }
        /** 채택 013 근거 과업. */
        public Task(UUID id,String text,Set<UUID> noticeEvidenceIds) { this(id,text,noticeEvidenceIds,EvidenceSource.ADOPTED_013); }
    }
    record Project(UUID id,String title,String description,String sourceType,Set<UUID> companyEvidenceIds) {
        public Project { Objects.requireNonNull(id);Objects.requireNonNull(title);Objects.requireNonNull(sourceType);
            companyEvidenceIds=Set.copyOf(companyEvidenceIds); }
    }
    /**
     * @param evidenceFallbackReason 모든 과업이 {@code EXTRACTION_CITATION}이면 {@link #FALLBACK_ADOPTION_HAS_NO_013}, 아니면 null.
     *                               한 요청에 두 출처가 섞이면 AI가 422로 거절하므로 여기서 먼저 막는다.
     */
    record Request(UUID companyId,DataBasis dataBasis,UUID profileRevisionId,long companyProfileVersion,
                   UUID noticeVersionId,List<Task> tasks,List<Project> projects,boolean companyComparisonCompleted,String evidenceFallbackReason) {
        public Request { Objects.requireNonNull(companyId);Objects.requireNonNull(dataBasis);Objects.requireNonNull(profileRevisionId);
            Objects.requireNonNull(noticeVersionId);if(companyProfileVersion<=0) throw new IllegalArgumentException();
            tasks=List.copyOf(tasks); projects=List.copyOf(projects);
            var sources=tasks.stream().map(Task::evidenceSource).distinct().toList();
            if(sources.size()>1) throw new IllegalArgumentException("Task evidence sources must not be mixed in one request");
            boolean fallback=!sources.isEmpty() && sources.getFirst()==EvidenceSource.EXTRACTION_CITATION;
            if(fallback ? !FALLBACK_ADOPTION_HAS_NO_013.equals(evidenceFallbackReason) : evidenceFallbackReason!=null)
                throw new IllegalArgumentException("Evidence fallback reason does not match the task evidence source"); }
        public Request(UUID companyId,DataBasis dataBasis,UUID profileRevisionId,long companyProfileVersion,
                       UUID noticeVersionId,List<Task> tasks,List<Project> projects,boolean companyComparisonCompleted) {
            this(companyId,dataBasis,profileRevisionId,companyProfileVersion,noticeVersionId,tasks,projects,companyComparisonCompleted,null);
        }
    }
    record Match(UUID taskId,boolean comparable,Relevance relevance,String nonComparableReason,
                 Set<UUID> noticeEvidenceIds,Set<UUID> companyEvidenceIds,Set<UUID> projectIds) {
        public Match { Objects.requireNonNull(taskId); noticeEvidenceIds=Set.copyOf(noticeEvidenceIds);
            companyEvidenceIds=Set.copyOf(companyEvidenceIds); projectIds=Set.copyOf(projectIds); }
    }
    record Response(List<Match> matches,String modelVersion,String promptVersion) {
        public Response { matches=List.copyOf(matches); }
    }
}
