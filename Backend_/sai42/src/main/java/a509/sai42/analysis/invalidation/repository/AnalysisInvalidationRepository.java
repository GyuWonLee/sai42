package a509.sai42.analysis.invalidation.repository;

import java.sql.Timestamp;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import a509.sai42.analysis.invalidation.api.AnalysisInvalidationCommand;

@Repository
public class AnalysisInvalidationRepository {
    private final JdbcTemplate jdbc;
    public AnalysisInvalidationRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }
    @Transactional(propagation = Propagation.MANDATORY)
    public int invalidate(AnalysisInvalidationCommand c) {
        if(c.targetType()==AnalysisInvalidationCommand.TargetType.NOTICE) {
            // This is a single application-unit path, not an announcement-to-children expansion.
            // The existing unit identity is immutable; actual mutation locks remain inside the SQL workflow.
            Boolean applicationUnit=jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM opportunity WHERE id=?::uuid AND unit_type='APPLICATION_UNIT')",
                Boolean.class,c.targetId());
            if(!Boolean.TRUE.equals(applicationUnit)) throw new IllegalArgumentException("Notice invalidation requires an existing application unit");
        }
        Integer count = jdbc.queryForObject("""
            SELECT sp_invalidate_analyses(?::uuid, ?::text, ?::text, ?::text,
                ?::uuid, ?::text, ?::timestamptz, ?::text)
            """, Integer.class, c.invalidationId(), c.reason().name(), c.targetType().name(),
            c.targetId(), c.companyId(), c.producer().name(), Timestamp.from(c.occurredAt()),
            c.targetType()==AnalysisInvalidationCommand.TargetType.COMPANY?"COMPANY_SHARED":null);
        if (count == null || count < 0) throw new IllegalStateException("무효화 반환값 오류");
        return count;
    }
}
