package a509.sai42.analysis.job.repository;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.analysis.job.dto.AnalysisJobStatusResponse;
import a509.sai42.analysis.job.dto.AnalysisJobStatusResponse.JobError;

@Repository
public class AnalysisJobQueryRepository {
    private final JdbcTemplate jdbc;
    public AnalysisJobQueryRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Optional<AnalysisJobStatusResponse> find(UUID companyId, UUID jobId, DataBasis basis) {
        return jdbc.query("""
            SELECT j.id, j.job_status, j.trigger_type, j.data_basis,
                   j.affected_notice_count, j.completed_notice_count, j.error_code
            FROM analysis_jobs j
            WHERE j.id = ? AND j.data_basis = ?
              AND (j.company_id = ? OR (j.company_id IS NULL AND EXISTS (
                  SELECT 1 FROM analysis_job_items i WHERE i.analysis_job_id = j.id
                    AND i.company_id = ? AND i.data_basis = j.data_basis)))
            """, (rs, row) -> new AnalysisJobStatusResponse(rs.getObject("id", UUID.class),
                rs.getString("job_status"), rs.getString("trigger_type"),
                DataBasis.valueOf(rs.getString("data_basis")), rs.getInt("affected_notice_count"),
                rs.getInt("completed_notice_count"), rs.getString("error_code") == null ? null
                    : new JobError("INTERNAL_ERROR")), jobId, basis.name(), companyId, companyId)
            .stream().findFirst();
    }
}
