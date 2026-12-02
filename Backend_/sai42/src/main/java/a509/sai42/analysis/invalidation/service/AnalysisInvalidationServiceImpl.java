package a509.sai42.analysis.invalidation.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import a509.sai42.analysis.invalidation.api.*;
import a509.sai42.analysis.invalidation.repository.AnalysisInvalidationRepository;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

@Service
public class AnalysisInvalidationServiceImpl implements AnalysisInvalidationService {
    private final AnalysisInvalidationRepository repository;
    public AnalysisInvalidationServiceImpl(AnalysisInvalidationRepository repository) { this.repository = repository; }
    @Override
    // Invalidation must roll back together with the originating deletion/cancellation.
    // Never silently create a standalone transaction when the caller forgot its boundary.
    @Transactional(propagation = Propagation.MANDATORY)
    public AnalysisInvalidationResult invalidate(AnalysisInvalidationCommand command) {
        try {
            return new AnalysisInvalidationResult(command.invalidationId(), repository.invalidate(command));
        } catch (RuntimeException ex) {
            // Do not expose SQL messages, evidence identifiers or source contents to the API.
            throw new BusinessException(CommonErrorCode.ANALYSIS_INVALIDATION_FAILED);
        }
    }
}
