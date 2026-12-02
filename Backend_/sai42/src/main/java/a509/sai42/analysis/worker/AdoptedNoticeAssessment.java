package a509.sai42.analysis.worker;

import java.util.*;
import org.springframework.transaction.support.TransactionTemplate;
import a509.sai42.analysis.input.*;
import a509.sai42.analysis.llm.api.*;
import a509.sai42.analysis.llm.api.NoticeMethodEnrichment.*;
import a509.sai42.analysis.llm.application.*;
import a509.sai42.analysis.llm.client.GmsNoticeMethodClient;
import a509.sai42.analysis.llm.persistence.*;

/** Opt-in adopted facts → recorded PDF method supplementation → ordinary classification/scoring. */
public final class AdoptedNoticeAssessment {
    private final NoticeFixedInputSource fixedInputs;private final NoticeAdoptedEvidenceSource evidence;
    private final NoticeAssessmentDocumentSource documents;private final GmsNoticeMethodClient methods;
    private final OperationalApprovedAssembler assembler;private final ThreeStageAssessmentService assessment;
    private final LedgerCallAdapter ledger;private final LedgerCallRegistrar registrar;
    private final TransactionTemplate reads;private final String owner;private final int leaseSeconds;
    public AdoptedNoticeAssessment(NoticeFixedInputSource fixedInputs,NoticeAdoptedEvidenceSource evidence,NoticeAssessmentDocumentSource documents,
            GmsNoticeMethodClient methods,OperationalApprovedAssembler assembler,ThreeStageAssessmentService assessment,
            LedgerCallAdapter ledger,LedgerCallRegistrar registrar,TransactionTemplate reads,String owner,int leaseSeconds){
        this(fixedInputs,evidence,documents,methods,assembler,assessment,ledger,registrar,reads,owner,leaseSeconds,null);
    }
    /** @param extractions 원문 추출 모드(11-17)의 공고 추출 입력. 고정한 묶음이 공고 추출이면 분석별 1단계 호출 없이 추출 행의 방식을 쓴다 */
    public AdoptedNoticeAssessment(NoticeFixedInputSource fixedInputs,NoticeAdoptedEvidenceSource evidence,NoticeAssessmentDocumentSource documents,
            GmsNoticeMethodClient methods,OperationalApprovedAssembler assembler,ThreeStageAssessmentService assessment,
            LedgerCallAdapter ledger,LedgerCallRegistrar registrar,TransactionTemplate reads,String owner,int leaseSeconds,
            a509.sai42.analysis.notice.ExtractedNoticeInputs extractions){
        this.fixedInputs=fixedInputs;this.evidence=evidence;this.documents=documents;this.methods=methods;this.assembler=assembler;this.assessment=assessment;
        this.ledger=ledger;this.registrar=registrar;this.reads=reads;this.owner=owner;this.leaseSeconds=leaseSeconds;this.extractions=extractions;
    }
    private final a509.sai42.analysis.notice.ExtractedNoticeInputs extractions;
    public AdoptedNoticePreparation prepare(ThreeStageAssessmentService.Request request){
        return reads.execute(tx->{
            var fixed=fixedInputs.fixedInput(request.noticeVersionId()).orElseThrow(()->hold("ADOPTED_INPUT_UNAVAILABLE"));
            if(!fixed.bundleId().equals(request.bundleId())||fixed.pointerSeq()!=request.pointerSeq())throw hold("ADOPTION_CHANGED");
            return new AdoptedNoticePreparation(fixed,evidence.current(request.noticeVersionId(),request.bundleId(),request.pointerSeq()));
        });
    }
    public ThreeStageAssessmentService.Result run(ThreeStageAssessmentService.Request request,RecordedChatCalls calls,String inputHash){
        AssessmentTransactionGuard.requireOutside(AssessmentFailure.Stage.EXTRACTION);
        if(!CanonicalHashing.isSha256Hex(inputHash))throw hold("ANALYSIS_INPUT_HASH_MISSING");
        if(a509.sai42.analysis.notice.GmsNoticeExtractionClient.PROMPT.equals(request.manifest().extraction().promptVersion()))
            return runExtracted(request,calls);
        if(!request.manifest().extraction().equals(methods.configuration())||calls==null)throw hold("ADOPTED_EXECUTION_NOT_FIXED");
        var prepared=prepare(request);
        var scope=new NoticeExtractionApproval.FixedScope(request.analysisId(),request.companyId(),request.dataBasis(),request.profileRevisionId(),
            request.noticeVersionId(),request.bundleId(),request.pointerSeq());
        // Verify the frozen company/profile and server judgments before spending on method supplementation.
        assembler.prepareAdopted(scope,prepared);
        var verified=documents.findFixedDocuments(request.noticeVersionId(),request.bundleId(),request.pointerSeq());
        prepared.requireDocuments(verified);
        var documentInput=new DocumentExtractionInput(request.extractionRequestId(),request.analysisId(),request.companyId(),request.dataBasis(),
            request.profileRevisionId(),request.noticeVersionId(),verified);
        var input=new Input(documentInput,prepared);
        if(!prepared.checksum().equals(prepare(request).checksum()))throw hold("ADOPTED_SOURCE_CHANGED");
        Map<UUID,String> supplemented;String responseChecksum;
        if(NoticeMethodEnrichment.scoped(request.manifest().extraction().promptVersion())){
            // v2 always reads the PDFs: a source conflict can exist even when every method is server-owned (price only).
            var fixed=new LedgerCallRegistrar.Fixed(request.analysisId(),inputHash,request.profileRevisionId());
            var refs=EvidenceRef.sorted(prepared.allowedEvidence().stream().map(AllowedEvidence::ref).toList());
            var registration=registrar.registration(fixed,AssessmentFailure.Stage.EXTRACTION,input.checksum(),request.manifest(),refs,null);
            var response=methods.recordedScoped(input,request.manifest(),ledger,registrar.attempt(request.extractionRequestId()),registration,owner,leaseSeconds);
            var validated=response.validate(input);
            // Unread pages or unresolved content keep the whole analysis on hold; the call stays recorded as received.
            if(!validated.documentsComplete())throw hold("ADOPTED_SOURCE_NOT_FULLY_READ");
            if(!prepared.checksum().equals(prepare(request).checksum()))throw hold("ADOPTED_SOURCE_CHANGED");
            var approved=assembler.assembleAdopted(scope,prepared,validated.methods(),response.checksum());
            return assessment.runAdopted(request,approved,calls,validated.review());
        }
        if(prepared.methodTargets().isEmpty()){
            supplemented=Map.of();responseChecksum=CanonicalHashing.sha256(Map.of("methods","SERVER_PRICE_ONLY","adoption",prepared.checksum()));
        }else{
            var fixed=new LedgerCallRegistrar.Fixed(request.analysisId(),inputHash,request.profileRevisionId());
            var refs=prepared.methodTargets().stream().flatMap(c->prepared.refs(c.criterionId()).stream()).toList();
            var registration=registrar.registration(fixed,AssessmentFailure.Stage.EXTRACTION,input.checksum(),request.manifest(),refs,null);
            var result=methods.recorded(input,request.manifest(),ledger,registrar.attempt(request.extractionRequestId()),registration,owner,leaseSeconds);
            supplemented=result.validate(input);responseChecksum=result.checksum();
        }
        if(!prepared.checksum().equals(prepare(request).checksum()))throw hold("ADOPTED_SOURCE_CHANGED");
        var approved=assembler.assembleAdopted(scope,prepared,supplemented,responseChecksum);
        return assessment.runAdopted(request,approved,calls);
    }
    /**
     * 원문 추출 모드(11-17): 고정한 묶음이 공고 추출이면 분석별 1단계 호출이 없다. 평가 항목·자격·과업·인용과 채점 방식이 모두
     * 공고 추출 행(분석 전에 공고 단위로 검증·저장됨)에 있으므로 그 값으로 채택 조립을 하고 분류·채점으로 간다.
     */
    private ThreeStageAssessmentService.Result runExtracted(ThreeStageAssessmentService.Request request,RecordedChatCalls calls){
        if(extractions==null||calls==null)throw hold("SOURCE_EXTRACTION_NOT_FIXED");
        var row=extractions.extraction(request.bundleId()).orElseThrow(()->hold("SOURCE_EXTRACTION_UNAVAILABLE"));
        if(request.pointerSeq()!=1)throw hold("SOURCE_EXTRACTION_POINTER_MISMATCH");
        var prepared=prepare(request);
        var scope=new NoticeExtractionApproval.FixedScope(request.analysisId(),request.companyId(),request.dataBasis(),request.profileRevisionId(),
            request.noticeVersionId(),request.bundleId(),request.pointerSeq());
        assembler.prepareAdopted(scope,prepared);
        Map<UUID,String> supplemented=new java.util.TreeMap<>();
        var all=a509.sai42.analysis.notice.ExtractedNoticeInputs.methods(row.items());
        prepared.methodTargets().forEach(c->{ if(all.containsKey(c.criterionId())) supplemented.put(c.criterionId(),all.get(c.criterionId())); });
        var approved=assembler.assembleAdopted(scope,prepared,supplemented,row.itemsChecksum());
        return assessment.runAdopted(request,approved,calls);
    }
    private static AssessmentFailure hold(String code){return new AssessmentFailure(AssessmentFailure.Stage.PLAN,AssessmentFailure.Kind.PLAN_NOT_READY,code+": adopted execution cannot continue");}
}
