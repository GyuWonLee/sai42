package a509.sai42.analysis.llm.application;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcOperations;
import a509.sai42.analysis.llm.api.CanonicalHashing;
import a509.sai42.analysis.llm.persistence.JdbcScoringPlanRepository;
import tools.jackson.databind.json.JsonMapper;
import static a509.sai42.analysis.llm.AssessmentFixtures.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JdbcScoringPlanRepositoryTest {
    @Test void changedInputDoesNotLoadPlanAndChangedManifestDoesNotQuery() {
        var manifest = manifest().withUpstream("a".repeat(64));
        var jdbc = mock(JdbcOperations.class);
        var repository = new JdbcScoringPlanRepository(jdbc, new JsonMapper(), manifest);
        UUID analysis = UUID.randomUUID();
        String changedInputHash = "b".repeat(64);
        assertThrows(IllegalArgumentException.class, () -> repository.findReusable(analysis, changedInputHash,
            manifest.withUpstream("c".repeat(64)).checksum()));
        verifyNoInteractions(jdbc);

        when(jdbc.queryForList(anyString(),eq(UUID.class),eq(analysis),eq(changedInputHash),eq(manifest.checksum())))
            .thenReturn(List.of());
        assertTrue(repository.findReusable(analysis,changedInputHash,manifest.checksum()).isEmpty());
        verify(jdbc).queryForList(anyString(),eq(UUID.class),eq(analysis),eq(changedInputHash),eq(manifest.checksum()));
        verifyNoMoreInteractions(jdbc);
    }
    @Test void writesCanonicalPlanAndReadsOnlyThroughTheGuardedDatabaseFunction() {
        var manifest = manifest();
        var plan = service(new ScriptedGateway(judgments()), new InMemoryPlans(), new InMemoryExecutions(),
            new InMemoryArtifacts()).run(request(seed(), manifest)).plan();
        var jdbc = mock(JdbcOperations.class);
        var json = new JsonMapper();
        var repository = new JdbcScoringPlanRepository(jdbc, json, manifest);
        UUID row = UUID.randomUUID();
        String manifestText = CanonicalHashing.canonicalJson(manifest);
        String register = "SELECT sp_be3_llm_register_plan(?, ?::jsonb, ?, ?::jsonb, ?)";
        when(jdbc.queryForObject(register, UUID.class, plan.analysisId(), CanonicalHashing.canonicalJson(plan),
            plan.canonicalTextForHash(), manifestText, manifestText)).thenReturn(row);
        repository.save(plan);

        when(jdbc.queryForList(anyString(), eq(UUID.class), eq(plan.analysisId()), eq(plan.inputHash()),
            eq(plan.manifestChecksum()))).thenReturn(List.of(row));
        String read = "SELECT sp_be3_llm_read_plan(?)::text";
        when(jdbc.queryForObject(read, String.class, row)).thenReturn(json.writeValueAsString(Map.of(
            "plan_canonical_text", plan.canonicalTextForHash(), "plan_hash", plan.planHash(),
            "manifest_canonical_text", manifestText, "manifest_checksum", plan.manifestChecksum())));
        assertEquals(plan, repository.findReusable(plan.analysisId(), plan.inputHash(), plan.manifestChecksum()).orElseThrow());
        verify(jdbc).queryForObject(read, String.class, row);

        when(jdbc.queryForList(anyString(), eq(UUID.class), eq(plan.analysisId()), eq(plan.inputHash()),
            eq(plan.manifestChecksum()))).thenReturn(List.of(row, UUID.randomUUID()));
        assertThrows(IllegalStateException.class,
            () -> repository.findReusable(plan.analysisId(), plan.inputHash(), plan.manifestChecksum()));
    }
}
