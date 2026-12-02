package a509.sai42.analysis.invalidation.service;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.analysis.invalidation.api.AnalysisInvalidationCommand;
import a509.sai42.analysis.invalidation.api.AnalysisInvalidationService;
import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidationGateway;
import a509.sai42.common.analysis.InvalidationResult;

@Component
@ConditionalOnProperty(name = "sai42.analysis.company-invalidation-gateway.enabled", havingValue = "true")
public class CompanyAnalysisInvalidationGateway implements AnalysisInvalidationGateway {
    private final AnalysisInvalidationService service;

    public CompanyAnalysisInvalidationGateway(AnalysisInvalidationService service) {
        this.service = service;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public InvalidationResult invalidate(AnalysisInvalidation request) {
        var reason = "COMPANY_DOCUMENT_DELETED".equals(request.reason())
            ? AnalysisInvalidationCommand.Reason.COMPANY_EVIDENCE_DELETED
            : AnalysisInvalidationCommand.Reason.valueOf(request.reason());
        var command = new AnalysisInvalidationCommand(request.invalidationId(), reason, request.companyId(),
            AnalysisInvalidationCommand.TargetType.valueOf(request.target().type()), request.target().id(),
            AnalysisInvalidationCommand.Producer.BE1, request.occurredAt());
        var result = service.invalidate(command);
        return new InvalidationResult(result.invalidationId(), result.invalidatedAnalysisCount());
    }
}
