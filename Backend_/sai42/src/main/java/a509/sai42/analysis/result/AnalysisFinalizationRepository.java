package a509.sai42.analysis.result;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.*;
@Repository
public class AnalysisFinalizationRepository {
    public enum Outcome { PUBLISHED, SUPERSEDED, QUALITY_NOT_ALLOWED }
    private record PublicationScope(UUID companyId, DataBasis basis) {}

    private final JdbcTemplate jdbc;
    private final MembershipQueryService memberships;
    public AnalysisFinalizationRepository(JdbcTemplate jdbc, MembershipQueryService memberships) {
        this.jdbc = jdbc;
        this.memberships = memberships;
    }
    /** Starts no transaction of its own and locks no analysis/item before the trusted workflow. */
    @Transactional(propagation=Propagation.MANDATORY)
    public Outcome finalizeAnalysis(UUID analysisId,UUID pointerId,UUID changeId,String eventKey) {
        Objects.requireNonNull(analysisId);Objects.requireNonNull(pointerId);Objects.requireNonNull(changeId);
        if(eventKey==null || eventKey.isBlank()) throw new IllegalArgumentException();
        String value=jdbc.queryForObject("SELECT sp_finalize_analysis(?::uuid,?::uuid,?::uuid,?::text)",String.class,
            analysisId,pointerId,changeId,eventKey);
        if(value==null) throw new IllegalStateException("Missing publication result");
        Outcome outcome = Outcome.valueOf(value);
        if (outcome == Outcome.PUBLISHED) {
            // The publication procedure holds the company lock until the caller commits.
            PublicationScope scope = jdbc.queryForObject("""
                SELECT p.company_id,a.data_basis
                FROM company_opportunity_analyses a
                JOIN company_profile_revisions p ON p.id=a.company_profile_revision_id
                WHERE a.id=?
                """, (row, index) -> new PublicationScope(row.getObject("company_id", UUID.class),
                    DataBasis.valueOf(row.getString("data_basis"))), analysisId);
            if (scope == null || !memberships.findAnalysisTargetCompanyIds(scope.basis()).contains(scope.companyId())) {
                throw new BusinessException(CommonErrorCode.COMPANY_ACCESS_DENIED);
            }
        }
        return outcome;
    }
}
