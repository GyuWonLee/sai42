package a509.sai42.analysis.invalidation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.*;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;
import a509.sai42.analysis.invalidation.api.*;
import a509.sai42.analysis.invalidation.api.AnalysisInvalidationCommand.*;
import a509.sai42.analysis.invalidation.repository.AnalysisInvalidationRepository;
import a509.sai42.analysis.invalidation.service.AnalysisInvalidationServiceImpl;
import a509.sai42.common.exception.BusinessException;

/** Verifies the Spring proxy boundary and actual PostgreSQL rollback, without enabling a Gateway. */
@Testcontainers
class AnalysisInvalidationTransactionTest {
    @Container static final PostgreSQLContainer DB = new PostgreSQLContainer("postgres:16-alpine");
    JdbcTemplate jdbc;
    TransactionTemplate tx;
    AnalysisInvalidationRepository repository;
    AnalysisInvalidationService service;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE IF NOT EXISTS tx_probe (id uuid PRIMARY KEY)");
        jdbc.execute("TRUNCATE tx_probe");
        var manager = new DataSourceTransactionManager(source);
        tx = new TransactionTemplate(manager);
        repository = mock(AnalysisInvalidationRepository.class);
        var proxy = new ProxyFactory(new AnalysisInvalidationServiceImpl(repository));
        proxy.addAdvice(interceptor(manager));
        service = (AnalysisInvalidationService) proxy.getProxy();
        when(repository.invalidate(any())).thenAnswer(call -> {
            jdbc.update("INSERT INTO tx_probe VALUES (?)", UUID.randomUUID());
            return 1;
        });
    }

    AnalysisInvalidationCommand command() {
        return new AnalysisInvalidationCommand(UUID.randomUUID(), Reason.COMPANY_PROFILE_ITEM_DELETED,
            UUID.randomUUID(), TargetType.COMPANY_PROFILE_ITEM, UUID.randomUUID(), Producer.BE1, Instant.now());
    }
    int rows() { return jdbc.queryForObject("SELECT count(*) FROM tx_probe", Integer.class); }
    TransactionInterceptor interceptor(PlatformTransactionManager manager) {
        var advice = new TransactionInterceptor();
        advice.setTransactionManager(manager);
        advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        return advice;
    }

    @Test void missingOriginTransactionIsRejectedBeforeSql() {
        assertThrows(IllegalTransactionStateException.class, () -> service.invalidate(command()));
        verifyNoInteractions(repository);
        assertEquals(0, rows());
    }
    @Test void directRepositoryProxyAlsoRequiresOriginTransaction() {
        var proxy = new ProxyFactory(new AnalysisInvalidationRepository(jdbc));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(interceptor(tx.getTransactionManager()));
        var guarded = (AnalysisInvalidationRepository) proxy.getProxy();
        assertThrows(IllegalTransactionStateException.class, () -> guarded.invalidate(command()));
    }
    @Test void successfulInvalidationCommitsWithOriginMutation() {
        tx.executeWithoutResult(status -> {
            assertEquals(1, service.invalidate(command()).invalidatedAnalysisCount());
            jdbc.update("INSERT INTO tx_probe VALUES (?)", UUID.randomUUID());
        });
        assertEquals(2, rows());
    }
    @Test void laterOriginFailureAlsoRollsBackInvalidation() {
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(status -> {
            service.invalidate(command());
            throw new IllegalStateException("origin mutation failed");
        }));
        assertEquals(0, rows());
    }
    @Test void caughtInvalidationFailureStillPreventsOriginCommit() {
        doAnswer(call -> {
            jdbc.update("INSERT INTO tx_probe VALUES (?)", UUID.randomUUID());
            throw new IllegalStateException("database failure");
        }).when(repository).invalidate(any());
        assertThrows(UnexpectedRollbackException.class, () -> tx.executeWithoutResult(status -> {
            assertThrows(BusinessException.class, () -> service.invalidate(command()));
            jdbc.update("INSERT INTO tx_probe VALUES (?)", UUID.randomUUID());
        }));
        assertEquals(0, rows());
    }
}
