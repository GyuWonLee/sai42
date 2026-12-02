package a509.sai42.analysis.llm.application;
import java.util.*;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource;
import a509.sai42.analysis.input.NoticeExtractionCandidateMappingSource.CandidateMapping;
import a509.sai42.analysis.input.NoticeFixedInputSource;
import a509.sai42.analysis.input.NoticeFixedInputSource.FixedInput;
import a509.sai42.analysis.llm.api.*;

/**
 * BE3 측 승인 조립(2026-11-06 포트 분리). BE2는 후보→고정 ID 대응({@link NoticeExtractionCandidateMappingSource})과
 * 고정 입력({@link NoticeFixedInputSource})만 제공하고, 판정·정책·seed는 BE3가 {@link ApprovedAssembler}로 만든다.
 *
 * <ol>
 *   <li>대응이 없으면 승인 대기(empty). 유료 2·3단계를 열지 않는다.</li>
 *   <li>고정 입력이 없거나 필요한 영역이 NOT_READY면 PLAN_NOT_READY(INPUT_NOT_READY). 유료 호출 전에 끝난다.</li>
 *   <li>과업 영역이 EMPTY_CONFIRMED(원천 0건·검수 확정 0건)면 보류하지 않는다. 과업 적합도는 9.6 없이
 *       UNDETERMINED로 판정하고, 결과는 분석 상세에만 보이며 추천 목록에서 빠진다.</li>
 *   <li>대응의 묶음(bundleId·pointerSeq)이 고정 입력의 묶음과 다르면 stale 대응이라 승인 대기로 되돌린다(재승인 필요).</li>
 *   <li>대응의 고정 ID가 고정 입력의 010·011·012 행에 없으면 VALIDATION 거절(대응과 묶음 불일치).</li>
 *   <li>방식 코드는 BE3가 정한다: 추출 종류 기본값 + 004 원문·평가 묶음 종류(PRICE 묶음 잎은 PRICE)로 보정한다. 원문은 보존만 한다.</li>
 * </ol>
 * 빈으로 등록하려면 BE2 두 포트와 {@link ApprovedAssembler} 구현이 모두 있어야 한다(없으면 three-stage 활성화 시 기동 실패가 의도).
 */
public final class MappedNoticeExtractionApproval implements NoticeExtractionApproval {
    /** BE3 내부: 고정 입력과 대응으로 seed(ClassificationInput)·서버 자격 판정·공식 채점 정책을 만든다. */
    public interface ApprovedAssembler {
        Approved assemble(DocumentExtractionInput input,DocumentExtractionResponse candidates,FixedInput fixedInput,
                          CandidateMapping mapping,Map<UUID,String> methods);
        /** 추출 없는 조립(11-13, 기준 0건): seed·서버 판정·판정 근거만. 공식 채점 정책은 null. 기본 구현은 지원하지 않는다. */
        default Approved assembleWithoutExtraction(FixedScope scope,FixedInput fixedInput) {
            throw new UnsupportedOperationException("This assembler has no extraction-free path");
        }
    }
    private final NoticeExtractionCandidateMappingSource mappings;
    private final NoticeFixedInputSource fixedInputs;
    private final ApprovedAssembler assembler;
    public MappedNoticeExtractionApproval(NoticeExtractionCandidateMappingSource mappings,NoticeFixedInputSource fixedInputs,ApprovedAssembler assembler) {
        this.mappings=Objects.requireNonNull(mappings); this.fixedInputs=Objects.requireNonNull(fixedInputs); this.assembler=Objects.requireNonNull(assembler);
    }
    @Override
    public Optional<Approved> findApproved(DocumentExtractionInput input,DocumentExtractionResponse candidates) {
        var mapping=mappings.findMapping(input.noticeVersionId(),candidates);
        if(mapping.isEmpty()) return Optional.empty();
        FixedInput fixed=fixedInputs.fixedInput(input.noticeVersionId())
            .orElseThrow(()->notReady("INPUT_NOT_READY: no adopted fixed input for notice version "+input.noticeVersionId()));
        if (!input.noticeVersionId().equals(fixed.noticeVersionId())) throw reject("Fixed notice version differs from the request");
        if(!fixed.ready()) throw notReady("INPUT_NOT_READY:"+String.join(",",fixed.notReadyAreas()));
        // 증명된 빈 과업(EMPTY_CONFIRMED)은 다음과 같이 처리한다: 자격·평가 단계는 진행하고, 과업 적합도는 9.6 없이
        // UNDETERMINED·103 0행(TaskFitAssessmentStage), 최종화가 증명을 다시 확인한 뒤 추천 목록에서만 뺀다.
        CandidateMapping m=mapping.orElseThrow();
        if(!m.bundleId().equals(fixed.bundleId()) || m.pointerSeq()!=fixed.pointerSeq()) return Optional.empty(); // stale mapping, wait for re-approval
        // 부분 대응은 승인하지 않는다. 추출 후보 하나라도 고정 ID가 없으면 실패가 아니라 승인 대기(REVIEWED 대상)다.
        if(!unmappedCandidates(m,candidates).isEmpty()) return Optional.empty();
        validateMapping(m,fixed,candidates);
        var representativeIds = new HashSet<UUID>();
        AssessmentDocument.distinctBySha256(input.documents()).documents()
            .forEach(document -> representativeIds.add(document.documentId()));
        if (!citationsReady(m, candidates) || candidates.candidates().stream()
            .filter(candidate -> m.candidateIds().containsKey(candidate.candidateId()))
            .flatMap(candidate -> candidate.citations().stream())
            .anyMatch(citation -> !representativeIds.contains(citation.documentId()))) return Optional.empty();
        Approved approved = assembler.assemble(input,candidates,fixed,m,methods(candidates,m,fixed));
        if (!m.candidateIds().equals(approved.candidateIds()) || !m.citationSpans().equals(approved.citationSpans())) {
            throw reject("Approved input changed the fixed candidate or citation mapping");
        }
        return Optional.of(approved);
    }
    /**
     * 추출 없는 승인: 고정 입력의 평가 영역이 EMPTY_CONFIRMED이고 012가 0건이면 서버 판정만으로 승인한다.
     * 고정 입력이 없거나 미준비·채택 묶음 불일치·기준이 있는 공고는 empty — 호출자가 지금처럼 추출 경로(그 경로의 보류 사유)로 간다.
     * 추출 없는 길에서 BE2 대응은 필요 없다(대응할 후보가 없다).
     */
    @Override
    public Optional<Approved> findApprovedWithoutExtraction(FixedScope scope) {
        var fixed=fixedInputs.fixedInput(scope.noticeVersionId()).orElse(null);
        if(fixed==null || !fixed.ready() || !fixed.bundleId().equals(scope.bundleId()) || fixed.pointerSeq()!=scope.pointerSeq()) return Optional.empty();
        if(fixed.criteriaArea().status()!=NoticeFixedInputSource.AreaStatus.EMPTY_CONFIRMED || !fixed.criteria().isEmpty()) return Optional.empty();
        if(fixed.criteriaArea().proofRef()==null) return Optional.empty();
        return Optional.of(assembler.assembleWithoutExtraction(scope,fixed));
    }
    /** 대응되지 않은 추출 후보 ID(추출 순서). 비어 있지 않으면 승인 대기다. */
    static List<String> unmappedCandidates(CandidateMapping mapping,DocumentExtractionResponse response) {
        return response.candidates().stream().map(DocumentExtractionResponse.Candidate::candidateId)
            .filter(id->!mapping.candidateIds().containsKey(id)).toList();
    }
    /** Require every approved citation to be traceable before opening the next paid stage. */
    static boolean citationsReady(CandidateMapping mapping, DocumentExtractionResponse response) {
        for (var candidate : response.candidates()) {
            if (!mapping.candidateIds().containsKey(candidate.candidateId())) continue;
            var spans = mapping.citationSpans().getOrDefault(candidate.candidateId(), List.of());
            for (var citation : candidate.citations()) {
                if (spans.stream().noneMatch(span -> matches(span, citation))) return false;
            }
            if (spans.stream().anyMatch(span -> candidate.citations().stream().filter(citation -> matches(span, citation)).distinct().count() != 1)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matches(NoticeExtractionCandidateMappingSource.CitationSpan span,
                                   DocumentExtractionResponse.Citation citation) {
        return span.matches(citation.documentId(), citation.page(), citation.location());
    }

    /** 대응의 모든 고정 ID가 고정 입력의 해당 영역 행에 있어야 한다. 후보 종류와 영역이 어긋나면 거절한다. */
    static void validateMapping(CandidateMapping m,FixedInput fixed,DocumentExtractionResponse candidates) {
        Set<UUID> rules=new HashSet<>(),criteria=new HashSet<>(),tasks=new HashSet<>();
        fixed.eligibilityRules().forEach(r->rules.add(r.ruleId())); fixed.criteria().forEach(c->criteria.add(c.criterionId())); fixed.tasks().forEach(t->tasks.add(t.taskId()));
        if (rules.size() != fixed.eligibilityRules().size() || criteria.size() != fixed.criteria().size()
            || tasks.size() != fixed.tasks().size()) {
            throw reject("Duplicate fixed input ID");
        }
        Set<UUID> weighted = new HashSet<>();
        boolean missingWeight = false;
        for (var weight : fixed.weights()) {
            if (!tasks.contains(weight.taskId()) || !weighted.add(weight.taskId())) {
                throw reject("Fixed weight refers to an unexpected or duplicate task");
            }
            missingWeight |= weight.weight() == null;
        }
        Set<UUID> mappedTasks = new HashSet<>();
        Map<String,DocumentExtractionResponse.Candidate> byId=new HashMap<>();
        for(var c:candidates.candidates()) byId.put(c.candidateId(),c);
        for(var e:m.candidateIds().entrySet()) {
            var candidate=byId.get(e.getKey());
            if(candidate==null) throw reject("Mapping refers to a candidate that was not extracted: "+e.getKey());
            boolean ok=switch(candidate.kind()) {
                case ELIGIBILITY -> rules.contains(e.getValue());
                case TASK -> tasks.contains(e.getValue());
                default -> candidate.kind().official() && criteria.contains(e.getValue());
            };
            if(!ok) throw reject("Mapping fixed ID is not in the adopted bundle for candidate "+e.getKey());
            if (candidate.kind() == DocumentExtractionResponse.Kind.TASK) mappedTasks.add(e.getValue());
        }
        if (!mappedTasks.equals(tasks)) throw notReady("INPUT_NOT_READY: adopted task mapping is incomplete");
        if (missingWeight || !weighted.equals(tasks)) {
            throw notReady("WEIGHTS_NOT_READY: fixed weights do not cover the adopted tasks");
        }
    }
    /**
     * 방식 코드(BE3 결정). 기본은 추출 종류(OFFICIAL_QUANTITATIVE→QUANTITATIVE, 그 외→QUALITATIVE)이고, 그 항목이 PRICE 묶음 잎이면 PRICE다.
     * 004 scoring_method_text는 코드로 쓰지 않고 보존만 한다. 배점 없는 항목은 조립에서 제외되므로 코드를 만들지 않는다.
     */
    static Map<UUID,String> methods(DocumentExtractionResponse candidates,CandidateMapping m,FixedInput fixed) {
        Map<String,NoticeFixedInputSource.StageKind> stageKind=new HashMap<>();
        fixed.stages().forEach(s->stageKind.put(s.evaluationStage(),s.kind()));
        Map<UUID,NoticeFixedInputSource.EvaluationCriterion> byCriterion=new HashMap<>();
        fixed.criteria().forEach(c->byCriterion.put(c.criterionId(),c));
        Map<UUID,String> methods=new LinkedHashMap<>();
        for(var c:candidates.candidates()) {
            if(!c.kind().official()) continue;
            UUID id=m.candidateIds().get(c.candidateId()); if(id==null) continue;
            var row=byCriterion.get(id); if(row==null || row.officialPoints()==null) continue;
            String method=c.kind()==DocumentExtractionResponse.Kind.OFFICIAL_QUANTITATIVE?"QUANTITATIVE":"QUALITATIVE";
            if(row.evaluationStage()!=null && stageKind.get(row.evaluationStage())==NoticeFixedInputSource.StageKind.PRICE) method="PRICE";
            methods.put(id,method);
        }
        return methods;
    }
    private static AssessmentFailure notReady(String message) { return new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,message); }
    private static AssessmentFailure reject(String message) { return new AssessmentFailure(AssessmentFailure.Stage.EXTRACTION,AssessmentFailure.Kind.VALIDATION,message); }
}
