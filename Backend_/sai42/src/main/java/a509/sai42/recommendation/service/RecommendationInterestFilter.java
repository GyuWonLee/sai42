package a509.sai42.recommendation.service;
import java.util.*;
import a509.sai42.recommendation.api.RecommendationInterestSource.*;
import a509.sai42.recommendation.api.NoticeCardSource.Classification;
public final class RecommendationInterestFilter {
    public boolean matches(List<Field> selected,Set<Classification> classifications) {
        for(var field:selected) if(field.kind()==Kind.TECH) for(var notice:classifications) {
            if(field.code().equals(notice.code()) || field.parentCode()==null && field.code().equals(notice.parentCode())
                || notice.parentCode()==null && notice.code().equals(field.parentCode())) return true;
        }
        return false;
    }
}
