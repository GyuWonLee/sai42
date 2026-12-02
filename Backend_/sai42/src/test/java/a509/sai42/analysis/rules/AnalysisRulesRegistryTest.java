package a509.sai42.analysis.rules;

import static org.junit.jupiter.api.Assertions.*;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.core.io.ClassPathResource;

class AnalysisRulesRegistryTest {
    @Test void loadsFrozenDefaultsAndRejectsUnknownVersions() {
        var registry = new AnalysisRulesRegistry(new MockEnvironment());
        var rules = registry.active();
        assertEquals("task-fit-v2", rules.version());
        // Independent golden digest: changing an existing version requires an explicit review here too.
        assertEquals("b7fa1c81f2e0191f891426fe24bebd9d1e833cc330172cd6b4f1d12749406b12", rules.checksum());
        assertEquals(new BigDecimal("0.5"), rules.minComparableRatio());
        assertEquals(new BigDecimal("0.7"), rules.highThreshold());
        assertEquals(new BigDecimal("0.2"), rules.mediumThreshold());
        var v1 = registry.require("task-fit-v1");
        assertEquals("97320017233b404be3b91b6fcb5088d542cba6e548fc2ca4bb56b9ecaa5af825", v1.checksum());
        assertEquals(new BigDecimal("0.4"), v1.mediumThreshold());
        assertEquals(new BigDecimal("0.6"), rules.relevance().get("PARTIAL"));
        assertThrows(UnsupportedOperationException.class, () -> rules.relevance().put("X", BigDecimal.ZERO));
        assertThrows(IllegalArgumentException.class, () -> registry.require("unknown"));
        assertThrows(IllegalArgumentException.class, () -> registry.require(null));
    }

    @Test void rejectsUnknownActiveVersionAtStartup() {
        assertThrows(IllegalArgumentException.class, () -> new AnalysisRulesRegistry(
            new MockEnvironment().withProperty("be3.analysis.rules-version", "unknown")));
    }

    @Test void rejectsModifiedHistoricalSettings() throws Exception {
        byte[] bytes = new ClassPathResource("analysis-rules/task-fit-v1.json").getContentAsByteArray();
        String original = new AnalysisRulesRegistry(new MockEnvironment()).active().checksum();
        bytes[0] ^= 1;
        assertThrows(IllegalStateException.class, () -> AnalysisRulesRegistry.decode("task-fit-v1", original, bytes));
    }

    @Test void rejectsOutOfRangeOrContradictoryRelevanceEvenWithMatchingChecksum() throws Exception {
        String source = new ClassPathResource("analysis-rules/task-fit-v1.json")
            .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        for (var setting : java.util.Map.of(
            "DIRECT", new BigDecimal("90"),
            "PARTIAL", new BigDecimal("-0.1"),
            "INDIRECT", new BigDecimal("0.8"),
            "NO_EVIDENCE", new BigDecimal("0.1")).entrySet()) {
            var json = new tools.jackson.databind.json.JsonMapper();
            var node = (tools.jackson.databind.node.ObjectNode) json.readTree(source);
            ((tools.jackson.databind.node.ObjectNode) node.get("relevance")).put(setting.getKey(), setting.getValue());
            byte[] bytes = json.writeValueAsBytes(node);
            String checksum = java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
            assertThrows(IllegalStateException.class,
                () -> AnalysisRulesRegistry.decode("task-fit-v1", checksum, bytes), setting.getKey());
        }
    }
}
