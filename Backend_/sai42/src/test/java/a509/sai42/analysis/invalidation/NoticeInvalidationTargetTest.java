package a509.sai42.analysis.invalidation;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import a509.sai42.analysis.invalidation.api.AnalysisInvalidationCommand;
import a509.sai42.analysis.invalidation.api.AnalysisInvalidationCommand.*;
import a509.sai42.analysis.invalidation.repository.AnalysisInvalidationRepository;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

class NoticeInvalidationTargetTest {
    JdbcTemplate jdbc=mock(JdbcTemplate.class);
    AnalysisInvalidationRepository repository=new AnalysisInvalidationRepository(jdbc);
    AnalysisInvalidationCommand command=new AnalysisInvalidationCommand(UUID.randomUUID(),Reason.NOTICE_CANCELLED,null,
        TargetType.NOTICE,UUID.randomUUID(),Producer.BE2,Instant.parse("2026-11-05T00:00:00Z"));
    @Test void announcementOrMissingUnitDoesNotInvokeInvalidationSql() {
        when(jdbc.queryForObject(startsWith("SELECT EXISTS"),eq(Boolean.class),eq(command.targetId()))).thenReturn(false);
        assertThrows(IllegalArgumentException.class,()->repository.invalidate(command));
        verify(jdbc,never()).queryForObject(contains("sp_invalidate_analyses"),eq(Integer.class),any(Object[].class));
    }
    @Test void applicationUnitKeepsOriginalEventAndAllCompanyBothBasisArguments() {
        when(jdbc.queryForObject(startsWith("SELECT EXISTS"),eq(Boolean.class),eq(command.targetId()))).thenReturn(true);
        when(jdbc.queryForObject(contains("sp_invalidate_analyses"),eq(Integer.class),any(Object[].class))).thenReturn(0);
        assertEquals(0,repository.invalidate(command));
        verify(jdbc).queryForObject(contains("sp_invalidate_analyses"),eq(Integer.class),eq(command.invalidationId()),eq("NOTICE_CANCELLED"),eq("NOTICE"),
            eq(command.targetId()),isNull(),eq("BE2"),eq(java.sql.Timestamp.from(command.occurredAt())),isNull());
    }
    @Test void systemCompanyCleanupUsesSharedBasisWithoutAnActor() {
        var service = mock(a509.sai42.analysis.invalidation.api.AnalysisInvalidationService.class);
        var gateway = new a509.sai42.analysis.invalidation.service.CompanyAnalysisInvalidationGateway(service);
        var company = UUID.randomUUID();
        var event = UUID.randomUUID();
        var at = Instant.parse("2026-11-06T00:00:00Z");
        var expected = new AnalysisInvalidationCommand(event, Reason.COMPANY_ABANDONED, company, TargetType.COMPANY,
            company.toString(), Producer.BE1, at);
        when(service.invalidate(expected)).thenAnswer(call -> {
            repository.invalidate(call.getArgument(0));
            throw new IllegalStateException("Database failure");
        });
        when(jdbc.queryForObject(contains("sp_invalidate_analyses"), eq(Integer.class), any(Object[].class))).thenReturn(0);
        assertThrows(IllegalStateException.class, () -> gateway.invalidate(new a509.sai42.common.analysis.AnalysisInvalidation(
            event, "COMPANY_ABANDONED", company, new a509.sai42.common.analysis.AnalysisInvalidation.Target("COMPANY", company.toString()), at)));
        verify(jdbc).queryForObject(contains("sp_invalidate_analyses"), eq(Integer.class), eq(event), eq("COMPANY_ABANDONED"),
            eq("COMPANY"), eq(company.toString()), eq(company), eq("BE1"), eq(java.sql.Timestamp.from(at)), eq("COMPANY_SHARED"));
    }
}
