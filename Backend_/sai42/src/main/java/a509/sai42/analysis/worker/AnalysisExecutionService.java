package a509.sai42.analysis.worker;
import org.springframework.stereotype.Service;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.transaction.*;
import org.springframework.transaction.support.*;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;
import a509.sai42.analysis.worker.AnalysisExecutionPipeline.*;
import a509.sai42.analysis.result.AnalysisFinalizationRepository;
/** Non-transactional coordinator: fixed input TX / model / result TX / publication TX. */
@Service
@ConditionalOnProperty(name="sai42.analysis-worker.enabled",havingValue="true")
public class AnalysisExecutionService {
    private final AnalysisExecutionPipeline steps; private final TransactionTemplate tx;
    private final AnalysisFinalizationRepository finalizer;
    private final MembershipQueryService memberships;
    /** 늦은 재저장 차단(11-10). null이면 점유를 확인하지 않는다(단위 시험 대역 전용). */
    private final AnalysisItemClaimRepository claims;
    public AnalysisExecutionService(AnalysisExecutionPipeline steps, PlatformTransactionManager manager,
        AnalysisFinalizationRepository finalizer, MembershipQueryService memberships) {
        this(steps,manager,finalizer,memberships,null);
    }
    @org.springframework.beans.factory.annotation.Autowired
    public AnalysisExecutionService(AnalysisExecutionPipeline steps, PlatformTransactionManager manager,
        AnalysisFinalizationRepository finalizer, MembershipQueryService memberships, AnalysisItemClaimRepository claims) {
        this.steps=steps;this.tx=new TransactionTemplate(manager);this.finalizer=finalizer;
        this.memberships=memberships;this.claims=claims;
    }
    public void execute(Claim claim) {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Worker orchestration must not join a source transaction");
        Stage stage=Stage.FIX_INPUT;
        try {
            requireMembership(claim);
            // 원문 추출 모드(11-17): 공고 단위 1단계(유료)는 트랜잭션 밖에서 입력 고정 전에 마친다
            steps.beforePrepare(claim);
            Draft draft=tx.execute(status->steps.prepare(claim));
            if(draft==null) throw new IllegalStateException("Missing fixed input");
            requireMembership(claim);
            stage=Stage.INFER;
            Inference result=steps.infer(claim,draft);
            if(result==null || !draft.modelVersion().equals(result.modelVersion()) || !draft.promptVersion().equals(result.promptVersion()))
                throw new IllegalStateException("Response model/prompt mismatch");
            // 유료 추론 동안 재큐잉·취소·새 세대 점유가 일어났으면 결과를 저장하지 않는다(저장 TX 전체 롤백)
            stage=Stage.SAVE_RESULTS; tx.executeWithoutResult(status->{ steps.persist(claim,draft,result); requireOwned(claim,true); });
            stage=Stage.FINALIZE; finalizeStored(claim,draft);
        } catch(RuntimeException ex) { steps.failed(claim,stage,ex); }
    }
    /** Recovery after committed results does not call the model or rewrite the fixed input. */
    public AnalysisFinalizationRepository.Outcome finalizeStored(Claim claim,Draft draft) {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Publication requires a separate transaction");
        return tx.execute(status->{
            requireMembership(claim);
            requireOwned(claim,false);
            steps.assertFinalizable(claim,draft);
            return finalizer.finalizeAnalysis(draft.analysisId(),IdGenerator.newId(),IdGenerator.newId(),
                "analysis:"+draft.analysisId()+":"+claim.requestSequence());
        });
    }
    private void requireOwned(Claim claim,boolean lock) {
        if(claims!=null && !claims.stillOwns(claim,lock))
            throw new IllegalStateException("CLAIM_LOST: the item was requeued, cancelled or claimed by a newer generation");
    }
    private void requireMembership(Claim claim) {
        if (!memberships.findAnalysisTargetCompanyIds(claim.basis()).contains(claim.companyId())) {
            throw new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED);
        }
    }
}
