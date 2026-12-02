package a509.sai42.analysis.job.service;

import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.analysis.job.dto.AnalysisJobStatusResponse;
import a509.sai42.analysis.job.repository.AnalysisJobQueryRepository;

@Service
public class AnalysisJobQueryService {
    private final MembershipQueryService memberships;
    private final AnalysisJobQueryRepository repository;
    public AnalysisJobQueryService(MembershipQueryService memberships, AnalysisJobQueryRepository repository) {
        this.memberships = memberships; this.repository = repository;
    }

    @Transactional(readOnly = true)
    public AnalysisJobStatusResponse get(UUID userId, UUID companyId, UUID jobId) {
        memberships.requireAuthenticated(userId);
        try {
            var access = memberships.requirePublicViewer(userId, companyId);
            return repository.find(companyId, jobId, access.dataBasis())
                .orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
        } catch (BusinessException ex) {
            if (ex.getErrorCode().status().value() == 403) {
                throw new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND);
            }
            throw ex;
        }
    }
}
