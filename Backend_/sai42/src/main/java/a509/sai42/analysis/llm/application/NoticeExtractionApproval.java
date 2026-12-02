package a509.sai42.analysis.llm.application;

import java.util.*;
import a509.sai42.analysis.llm.api.*;

/**
 * BE2 approval boundary (계약 4.3). Empty means wait for review, not success or automatic adoption.
 * The approval supplies the fixed IDs for the extracted candidates; stage 2 rebuilds its criteria from those candidates.
 *
 * <p><b>구현 주체는 BE2다</b>(채택 묶음·고정 ID 소유, DB-03 2부·DB-10). BE3는 이 포트만 소비하며 대체 구현을 두지 않는다.
 * 빈이 없으면 three-stage 활성화 시 기동이 실패하는 것이 의도다(승인 경계 없이 유료 2·3단계를 열지 않음).</p>
 *
 * <p><b>candidateIds 대응 규칙</b>(추출 candidateId → 고정 ID):</p>
 * <ul>
 *   <li>ELIGIBILITY 후보 → 010 eligibility_rule id. 추출된 참가 조건마다 구조화 규칙이 하나 있어야 하며 없으면 조립이 거절한다.</li>
 *   <li>OFFICIAL_* 후보 → 012 evaluation_criterion id. 부모·자식 모두 대응하고, 배점(004 official_points) 없는 항목은 대응은 하되
 *       채점 잎에서 제외된다. 자식은 가장 가까운 배점 있는 조상에 다시 연결된다.</li>
 *   <li>TASK 후보 → 011 requirement(S3 안정 과업 ID). 같은 추출 결과에서 두 후보가 한 고정 ID로 가지 않는다.</li>
 *   <li>대응은 추출 체크섬({@code extractionChecksum})에 고정된다. 추출 결과가 바뀌면 새 승인이 필요하다.</li>
 *   <li>{@code methods}: BE3 방식 코드(QUALITATIVE·QUANTITATIVE·PRICE 등)만 넣는다. 004 {@code scoring_method_text} 원문은
 *       DB-10 DTO의 별도 칸으로 받고 방식 코드는 BE3가 정한다. 원문이 NULL이고 배점이 있으면 BE3가 PLAN_NOT_READY(METHOD_MISSING)로 끝낸다.</li>
 * </ul>
 */
public interface NoticeExtractionApproval {
    /**
     * @param fixedInput    BE3-structured seed: catalog, structured eligibility rules (for server judgments), company evidence,
     *                      selection and coverage. Its official criteria and tasks are replaced by the extracted ones.
     * @param candidateIds  extraction candidateId → fixed ruleId / criterionId / taskId agreed with BE2
     * @param methods       criterionId → BE3 method code when the default by kind does not apply (e.g. PRICE, PROPOSAL)
     * @param citationSpans candidateId → 009 evidence_span mapping of its citations (BE2 11-07). The mapped approval path requires every adopted citation to have a 009 span
     */
    /**
     * @param judgmentEvidence 충족 서버 판정 → 그 판정을 실제로 뒷받침한 회사 근거(056 ID, 11-13). 추출·분류 없이 계획을 만드는 경로가
     *                         계획의 자격 근거로 봉인한다. 분류를 부르는 경로는 지금처럼 분류 gate 근거를 쓴다
     */
    record Approved(String extractionChecksum, ClassificationInput fixedInput, Map<String,UUID> candidateIds, Map<UUID,String> methods,
                    Map<UUID,a509.sai42.analysis.eligibility.JudgmentStatus> judgments,
                    a509.sai42.analysis.eligibility.JudgmentStatus eligibilitySummary, OfficialScoringPolicy scoringPolicy,
                    Map<String,List<a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan>> citationSpans,
                    Map<UUID,Set<UUID>> judgmentEvidence) {
        public Approved(String extractionChecksum, ClassificationInput fixedInput, Map<String,UUID> candidateIds, Map<UUID,String> methods,
                        Map<UUID,a509.sai42.analysis.eligibility.JudgmentStatus> judgments,
                        a509.sai42.analysis.eligibility.JudgmentStatus eligibilitySummary, OfficialScoringPolicy scoringPolicy) {
            this(extractionChecksum,fixedInput,candidateIds,methods,judgments,eligibilitySummary,scoringPolicy,Map.of());
        }
        public Approved(String extractionChecksum, ClassificationInput fixedInput, Map<String,UUID> candidateIds, Map<UUID,String> methods,
                        Map<UUID,a509.sai42.analysis.eligibility.JudgmentStatus> judgments,
                        a509.sai42.analysis.eligibility.JudgmentStatus eligibilitySummary, OfficialScoringPolicy scoringPolicy,
                        Map<String,List<a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan>> citationSpans) {
            this(extractionChecksum,fixedInput,candidateIds,methods,judgments,eligibilitySummary,scoringPolicy,citationSpans,Map.of());
        }
        public Approved {
            Objects.requireNonNull(extractionChecksum); Objects.requireNonNull(fixedInput);
            candidateIds=Collections.unmodifiableMap(new LinkedHashMap<>(candidateIds)); methods=Collections.unmodifiableMap(new LinkedHashMap<>(methods));
            judgments=Collections.unmodifiableMap(new LinkedHashMap<>(judgments));
            var spans=new LinkedHashMap<String,List<a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CitationSpan>>();
            Objects.requireNonNull(citationSpans).forEach((candidate,list)->spans.put(candidate,List.copyOf(list)));
            citationSpans=Collections.unmodifiableMap(spans);
            var evidence=new LinkedHashMap<UUID,Set<UUID>>(); var judged=judgments;
            Objects.requireNonNull(judgmentEvidence).forEach((rule,ids)->{
                if(judged.get(rule)!=a509.sai42.analysis.eligibility.JudgmentStatus.SATISFIED) throw new IllegalArgumentException("Judgment evidence is only for a satisfied judgment");
                if(!ids.isEmpty()) evidence.put(rule,Collections.unmodifiableSet(new LinkedHashSet<>(ids)));
            });
            judgmentEvidence=Collections.unmodifiableMap(evidence);
        }
    }
    Optional<Approved> findApproved(DocumentExtractionInput input, DocumentExtractionResponse candidates);

    /** 추출 없는 승인의 범위(11-13, 기준 0건): 이 분석이 고정한 식별자만. 문서는 읽지 않는다. */
    record FixedScope(UUID analysisId, UUID companyId, a509.sai42.common.domain.DataBasis dataBasis, UUID profileRevisionId, UUID noticeVersionId,
                      UUID bundleId, long pointerSeq) {
        public FixedScope {
            Objects.requireNonNull(analysisId); Objects.requireNonNull(companyId); Objects.requireNonNull(dataBasis);
            Objects.requireNonNull(profileRevisionId); Objects.requireNonNull(noticeVersionId); Objects.requireNonNull(bundleId);
            if(pointerSeq<=0) throw new IllegalArgumentException("pointerSeq");
        }
    }
    /**
     * 추출·분류 없는 승인: 고정 입력의 평가 영역이 EMPTY_CONFIRMED(자동검토 증명 있음)이고 고정 012 항목이 0건일 때만
     * 값이 있다. 서버 자격 판정과 그 근거만 싣고 공식 채점 정책은 null이다. 그 밖(기준이 있음·영역 미준비·채택 묶음이 바뀜)은 empty이며,
     * 호출자는 지금처럼 추출 경로로 간다. 기본 구현은 항상 empty(이전 구성).
     */
    default Optional<Approved> findApprovedWithoutExtraction(FixedScope scope) { return Optional.empty(); }
}
