package a509.sai42.analysis.invalidation;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import a509.sai42.analysis.invalidation.api.*;
import a509.sai42.analysis.invalidation.api.AnalysisInvalidationCommand.*;
import a509.sai42.analysis.invalidation.repository.AnalysisInvalidationRepository;
import a509.sai42.analysis.invalidation.service.AnalysisInvalidationServiceImpl;
import a509.sai42.common.exception.*;

class AnalysisInvalidationServiceTest {
    final AnalysisInvalidationRepository repository = mock(AnalysisInvalidationRepository.class);
    final AnalysisInvalidationService service = new AnalysisInvalidationServiceImpl(repository);
    AnalysisInvalidationCommand notice() {
        return new AnalysisInvalidationCommand(UUID.randomUUID(), Reason.NOTICE_CANCELLED, null,
            TargetType.NOTICE, UUID.randomUUID(), Producer.BE2, Instant.now());
    }
    @Test void noticeCancellationDelegatesWithoutCompanyOrBasisRestriction() {
        var command = notice(); when(repository.invalidate(command)).thenReturn(8);
        assertEquals(new AnalysisInvalidationResult(command.invalidationId(), 8), service.invalidate(command));
    }
    @Test void failureIsSafeAndPropagatesToOriginatingTransaction() {
        var command = notice(); when(repository.invalidate(command)).thenThrow(new IllegalStateException("secret SQL"));
        var ex = assertThrows(BusinessException.class, () -> service.invalidate(command));
        assertEquals(CommonErrorCode.ANALYSIS_INVALIDATION_FAILED, ex.getErrorCode());
        assertFalse(ex.getMessage().contains("secret"));
    }
    @Test void wrongReasonTargetOrMissingCompanyIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new AnalysisInvalidationCommand(UUID.randomUUID(),
            Reason.COMPANY_EVIDENCE_DELETED, null, TargetType.COMPANY_DOCUMENT,
            UUID.randomUUID(), Producer.BE1, Instant.now()));
        assertThrows(IllegalArgumentException.class, () -> new AnalysisInvalidationCommand(UUID.randomUUID(),
            Reason.COMPANY_EVIDENCE_DELETED, UUID.randomUUID(), TargetType.NOTICE,
            UUID.randomUUID(), Producer.BE1, Instant.now()));
    }
}
