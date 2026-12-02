package a509.sai42.analysis.input;
import java.time.Instant;
import java.util.*;

/**
 * BE2 구현 포트: 1단계 추출 후보 → 고정 ID 대응만 BE2가 책임진다. 판정·정책·seed는 BE3가 조립한다
 * ({@code MappedNoticeExtractionApproval}).
 *
 * <p>대응 규칙(계약 4.3): ELIGIBILITY 후보 → 010 eligibility_rule id, OFFICIAL_* 후보 → 012 evaluation_criterion id(부모·자식 모두),
 * TASK 후보 → 011 requirement(S3 안정 과업 ID). 한 고정 ID에 두 후보를 대응하지 않는다. 대응은 추출 체크섬에 고정되며
 * 추출 결과가 바뀌면 새 대응이 필요하다. 고정 ID는 {@code bundleId}·{@code pointerSeq}가 가리키는 채택 묶음의 R 행이다.</p>
 *
 * <p>비어 있으면 "승인 대기"다. 성공·자동 채택이 아니며 BE3는 유료 2·3단계를 열지 않는다.</p>
 */
public interface NoticeExtractionCandidateMappingSource {
    /**
     * BE2가 후보(candidateId·kind·citations)를 보고 대응을 계산·저장한다. 저장 키는
     * (공고 버전, {@code candidates.checksum()}, 묶음, 포인터)이며 같은 입력이면 같은 값을 돌려준다.
     * <p>계약: 추출 후보 <b>전부</b>가 대응되고 채택 과업 전부가 대응될 때만 값을 준다. 하나라도 남으면 empty(승인 대기, REVIEWED 대상)다.
     * BE3도 덜 대응된 값이 오면 승인 대기로 처리한다. 이전 체크섬 시그니처는 11-10 BE2 동의로 지웠다.
     * <p>다:1(후보 둘 이상이 같은 고정 ID, 예: 한 010 조건을 두 후보로 나눠 뽑음)은 대응하지 않고 empty(승인 대기, 사람 검토)로 준다.
     * 인용을 합치는 자동 대응은 하지 않는다(11-10). 값으로는 {@link CandidateMapping} 불변식이 막는다.
     */
    Optional<CandidateMapping> findMapping(UUID noticeVersionId,a509.sai42.analysis.llm.api.DocumentExtractionResponse candidates);
    enum ApprovalSource { AUTO_MATCH, REVIEWED }
    /**
     * @param candidateIds   추출 candidateId → 고정 ID
     * @param bundleId       대응이 가리키는 채택 묶음. BE3는 고정 입력의 묶음과 대조해 다르면 stale로 본다
     * @param pointerSeq     그 묶음의 채택 포인터 세대
     * @param approvedAt     대응 확정 시각
     * @param approvalSource 자동 매칭인지 사람 검토인지. 누가 승인하는지는 BE2 결정이며 BE3는 기록만 한다
     */
    /**
     * 추출 인용(page·location) → 009 evidence_span 대응(BE2 11-07). 한 인용이 여러 블록에 걸치면 읽는 순서대로 전부 준다.
     * 009는 006 문서 + span_key로 고정되며 채택 묶음과 무관하다. quote 해시는 인용 전체 기준이라 BE3가 그대로 유지한다.
     *
     * @param documentId 006 document owning the 009 span
     * @param page   009 page_no. NULL when the source block has no page; match by document and location then
     * @param spanId 009 evidence_span id
     * @param order  같은 인용 안의 읽는 순서(0부터)
     */
    record CitationSpan(UUID documentId,Integer page,String location,UUID spanId,int order) {
        public CitationSpan {
            Objects.requireNonNull(documentId);
            Objects.requireNonNull(spanId);
            if(page!=null && page<1 || location==null || location.isBlank() || order<0) throw new IllegalArgumentException("CitationSpan");
        }
        public boolean matches(UUID citedDocumentId, int citedPage, String citedLocation) {
            return documentId.equals(citedDocumentId) && location.equals(citedLocation)
                && (page == null || page == citedPage);
        }
    }
    /** @param citationSpans candidateId → 그 후보 인용들의 009 대응. 인용이 있는 채택 후보는 모든 인용에 009 대응이 필요하다. 누락 시 승인 대기이며 006으로 대체하지 않는다. */
    record CandidateMapping(Map<String,UUID> candidateIds,UUID bundleId,long pointerSeq,Instant approvedAt,ApprovalSource approvalSource,
                            Map<String,List<CitationSpan>> citationSpans) {
        public CandidateMapping(Map<String,UUID> candidateIds,UUID bundleId,long pointerSeq,Instant approvedAt,ApprovalSource approvalSource) {
            this(candidateIds,bundleId,pointerSeq,approvedAt,approvalSource,Map.of());
        }
        public CandidateMapping {
            Objects.requireNonNull(bundleId); Objects.requireNonNull(approvedAt); Objects.requireNonNull(approvalSource);
            if(pointerSeq<=0) throw new IllegalArgumentException("pointerSeq must be >= 1");
            candidateIds=Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(candidateIds)));
            if(candidateIds.isEmpty()) throw new IllegalArgumentException("candidateIds must not be empty");
            for(var e:candidateIds.entrySet()) if(e.getKey()==null || e.getKey().isBlank() || e.getValue()==null) throw new IllegalArgumentException("candidateIds entry");
            if(new HashSet<>(candidateIds.values()).size()!=candidateIds.size()) throw new IllegalArgumentException("Two candidates map to one fixed ID");
            var spans=new LinkedHashMap<String,List<CitationSpan>>(); final Map<String,UUID> mapped=candidateIds;
            Objects.requireNonNull(citationSpans).forEach((candidate,list)->{
                if(!mapped.containsKey(candidate)) throw new IllegalArgumentException("citationSpans for an unmapped candidate: "+candidate);
                spans.put(candidate,List.copyOf(list));
            });
            citationSpans=Collections.unmodifiableMap(spans);
        }
    }
}
