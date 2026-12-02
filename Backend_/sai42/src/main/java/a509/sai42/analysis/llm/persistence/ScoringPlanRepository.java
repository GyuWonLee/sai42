package a509.sai42.analysis.llm.persistence;
import java.util.*;
import a509.sai42.analysis.llm.api.ScoringPlan;
/** Immutable plan storage port. A plan is reusable only for the same input hash and the same execution manifest. */
public interface ScoringPlanRepository {
    void save(ScoringPlan plan);
    Optional<ScoringPlan> findReusable(UUID analysisId,String inputHash,String manifestChecksum);
    /** 분석마다 다른 실행 구성으로 등록한다(11-11). 원장 저장소는 실행 구성 본문을 함께 남긴다. 기본은 체크섬만 쓰는 이전 방식 */
    default void save(ScoringPlan plan,a509.sai42.analysis.llm.api.AssessmentExecutionManifest manifest) { save(plan); }
    default Optional<ScoringPlan> findReusable(UUID analysisId,String inputHash,a509.sai42.analysis.llm.api.AssessmentExecutionManifest manifest) {
        return findReusable(analysisId,inputHash,manifest.checksum());
    }
}
