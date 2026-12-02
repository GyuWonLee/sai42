package a509.sai42.analysis.llm.persistence;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcOperations;
import a509.sai42.analysis.llm.api.AssessmentExecutionManifest;
import a509.sai42.analysis.llm.api.CanonicalHashing;
import a509.sai42.analysis.llm.api.ScoringPlan;
import tools.jackson.databind.json.JsonMapper;

/** Uses one fixed execution manifest and the worker's least-privilege connection. */
public final class JdbcScoringPlanRepository implements ScoringPlanRepository {
    private final JdbcOperations jdbc;
    private final JsonMapper json;
    private final String manifestText;
    private final String manifestChecksum;

    public JdbcScoringPlanRepository(JdbcOperations jdbc, JsonMapper json, AssessmentExecutionManifest manifest) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.json = Objects.requireNonNull(json);
        this.manifestText = CanonicalHashing.canonicalJson(Objects.requireNonNull(manifest));
        this.manifestChecksum = manifest.checksum();
    }

    @Override
    public void save(ScoringPlan plan) {
        requireManifest(plan.manifestChecksum());
        ScoringPlan sealed = plan.sealed();
        Objects.requireNonNull(jdbc.queryForObject(
            "SELECT sp_be3_llm_register_plan(?, ?::jsonb, ?, ?::jsonb, ?)", UUID.class,
            sealed.analysisId(), CanonicalHashing.canonicalJson(sealed), sealed.canonicalTextForHash(),
            manifestText, manifestText));
    }

    @Override
    public Optional<ScoringPlan> findReusable(UUID analysisId, String inputHash, String checksum) {
        requireManifest(checksum);
        var ids = jdbc.queryForList("""
            SELECT id FROM analysis_llm_ledger
            WHERE kind = 'PLAN' AND analysis_id = ? AND input_hash = ? AND manifest_checksum = ?
            LIMIT 2
            """, UUID.class, analysisId, inputHash, checksum);
        if (ids.isEmpty()) return Optional.empty();
        if (ids.size() != 1) throw new IllegalStateException("Multiple scoring plans match the fixed input");

        String envelope = jdbc.queryForObject("SELECT sp_be3_llm_read_plan(?)::text", String.class, ids.getFirst());
        var stored = json.readTree(Objects.requireNonNull(envelope));
        String canonical = stored.path("plan_canonical_text").asString();
        ScoringPlan plan = json.readValue(canonical, ScoringPlan.class).sealed();
        if (!analysisId.equals(plan.analysisId()) || !inputHash.equals(plan.inputHash())
            || !checksum.equals(plan.manifestChecksum()) || !checksum.equals(stored.path("manifest_checksum").asString())
            || !manifestText.equals(stored.path("manifest_canonical_text").asString())
            || !canonical.equals(plan.canonicalTextForHash()) || !plan.planHash().equals(stored.path("plan_hash").asString())) {
            throw new IllegalStateException("Stored scoring plan differs from the fixed identity");
        }
        return Optional.of(plan);
    }

    private void requireManifest(String checksum) {
        if (!manifestChecksum.equals(checksum)) {
            throw new IllegalArgumentException("Scoring plan manifest differs from the fixed execution manifest");
        }
    }
}
