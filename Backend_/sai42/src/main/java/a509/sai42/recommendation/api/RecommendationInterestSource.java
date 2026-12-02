package a509.sai42.recommendation.api;
import java.util.*;
/** Current BE1 interests, separate from the frozen company profile. Owner adapter still required. */
public interface RecommendationInterestSource {
    Snapshot current(UUID companyId);
    enum Kind { TECH, INDUSTRY }
    record Field(String code,Kind kind,String parentCode) {
        public Field { if(code==null || code.isBlank() || kind==null || parentCode!=null && parentCode.isBlank()) throw new IllegalArgumentException(); }
    }
    record Snapshot(UUID companyId,long version,List<Field> fields) {
        public Snapshot { Objects.requireNonNull(companyId); fields=List.copyOf(fields);
            if(version<0 || !fields.isEmpty() && version==0) throw new IllegalArgumentException(); }
    }
}
