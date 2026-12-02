package a509.sai42.reanalysis.service;

import a509.sai42.analysis.rules.AnalysisRulesRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ApplicationContextGateway {
    private final AnalysisRulesRegistry rules;
    private final JdbcTemplate jdbc;

    public ApplicationContextGateway(AnalysisRulesRegistry rules, JdbcTemplate jdbc) {
        this.rules = rules;
        this.jdbc = jdbc;
    }

    public record Context(String normalizedJson, String rulesVersion) {}

    /** Only the database normalizes/hashes context; the registry validates the accepted rules version. */
    @Transactional(propagation = Propagation.MANDATORY)
    public Context prepare() {
        String version = rules.active().version();
        String normalized = jdbc.queryForObject(
            "SELECT fn_be3_normalize_application_context('{}'::jsonb)::text", String.class);
        return new Context(normalized, version);
    }
}
