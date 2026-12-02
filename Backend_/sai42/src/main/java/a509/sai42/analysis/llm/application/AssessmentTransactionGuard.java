package a509.sai42.analysis.llm.application;

import org.springframework.transaction.support.TransactionSynchronizationManager;
import a509.sai42.analysis.llm.api.AssessmentFailure;

/** DB-07: a direct service/client call must not hold the originating mutation's transaction during inference. */
public final class AssessmentTransactionGuard {
    private AssessmentTransactionGuard() {}
    public static void requireOutside(AssessmentFailure.Stage stage) {
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new AssessmentFailure(stage,AssessmentFailure.Kind.VALIDATION,
                "LLM inference requires a separate non-transactional execution boundary");
    }
}
