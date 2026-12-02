package a509.sai42.recommendation.service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.company.api.CompanyInterestQueryService;
import a509.sai42.reanalysis.api.ReanalysisInterestSource;
import a509.sai42.recommendation.api.RecommendationInterestSource;

@Component
public class CompanyInterestSourceAdapter implements RecommendationInterestSource, ReanalysisInterestSource {
    private final CompanyInterestQueryService interests;

    public CompanyInterestSourceAdapter(CompanyInterestQueryService interests) {
        this.interests = interests;
    }

    @Override
    public Snapshot current(UUID companyId) {
        var current = interests.findCurrent(companyId);
        if (current == null || !companyId.equals(current.companyId())) {
            throw new IllegalStateException("Company interest response does not match the request");
        }
        return new Snapshot(current.companyId(), current.version(), current.fields().stream()
            .map(field -> new Field(field.code(), Kind.valueOf(field.kind()), field.parentCode()))
            .toList());
    }

    @Override
    public Map<String, Object> criteria(UUID companyId, DataBasis basis) {
        // Interest preferences belong to the company and are shared across both data bases.
        var current = current(companyId);
        var technologyFields = current.fields().stream()
            .filter(field -> field.kind() == Kind.TECH)
            .map(CompanyInterestSourceAdapter::technologyCriterion)
            .toList();
        if (technologyFields.isEmpty()) {
            return Map.of();
        }
        return Map.of("techFields", technologyFields);
    }

    private static Map<String, String> technologyCriterion(Field field) {
        var criterion = new LinkedHashMap<String, String>();
        criterion.put("code", field.code());
        if (field.parentCode() != null) {
            criterion.put("parentCode", field.parentCode());
        }
        return Map.copyOf(criterion);
    }
}
