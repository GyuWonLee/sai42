package a509.sai42.analysis.input;
import java.util.UUID;
/** BE3 consumer port, not authorization to query BE2 tables directly. No permissive adapter. */
public interface QualityTransitionSource {
    Decision current(UUID noticeVersionId);
    record Decision(UUID noticeVersionId,UUID transitionId,long transitionSeq,String permissionPolicyVersion,
                    boolean allowedForAnalysis,boolean allowedForPublication) {
        public Decision {
            if(noticeVersionId==null || transitionId==null || transitionSeq<=0 || permissionPolicyVersion==null
                || permissionPolicyVersion.isBlank()) throw new IllegalArgumentException("Invalid quality identity");
        }
    }
}
