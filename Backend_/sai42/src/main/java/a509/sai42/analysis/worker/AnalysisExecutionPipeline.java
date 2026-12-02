package a509.sai42.analysis.worker;
import java.util.*;
import a509.sai42.analysis.worker.AnalysisItemClaimRepository.Claim;
/** All methods must be implemented by the real source/result adapter before the worker can be enabled. */
public interface AnalysisExecutionPipeline {
    /** Verifies owner APIs, input schema/hash, 103 storage, SQL/grants, models and zero-target policy BEFORE claiming. */
    void assertReady();
    /** 입력 고정 전, 트랜잭션 밖 준비(원문 추출 모드의 공고 단위 1단계, 11-17). 기본은 아무것도 하지 않는다. */
    default void beforePrepare(Claim claim) {}
    /** Transaction 1: fixed input and RUNNING draft; model/prompt versions are already fixed. */
    Draft prepare(Claim claim);
    /** Outside any transaction. Must not perform implicit paid retry. */
    Inference infer(Claim claim,Draft draft);
    /** Transaction 2: full result set, final quality decision and execution ownership validation. No publication. */
    void persist(Claim claim,Draft draft,Inference inference);
    /** Approved failure handling only. Must preserve committed results for finalization recovery. */
    void failed(Claim claim,Stage stage,RuntimeException failure);
    /** Called inside the separate finalization TX; implementation may hold publication. */
    default void assertFinalizable(Claim claim,Draft draft) {}
    enum Stage { FIX_INPUT, INFER, SAVE_RESULTS, FINALIZE }
    record Draft(UUID analysisId,String inputHash,String modelVersion,String promptVersion) {
        public Draft { Objects.requireNonNull(analysisId);
            if(inputHash==null || !inputHash.matches("[0-9a-f]{64}") || modelVersion==null || modelVersion.isBlank()
                || promptVersion==null || promptVersion.isBlank()) throw new IllegalArgumentException(); }
    }
    record Inference(String modelVersion,String promptVersion,String rawResponse) {
        public Inference { if(modelVersion==null || promptVersion==null || rawResponse==null || rawResponse.isBlank()) throw new IllegalArgumentException(); }
    }
}
