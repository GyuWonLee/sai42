package a509.sai42.analysis.llm.application;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import a509.sai42.analysis.llm.api.CanonicalHashing;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class CanonicalHashVectorsTest {
    @Test void existingJavaContractMatchesFrozenCanonicalTextBytesAndDigest() throws Exception {
        var reordered = new LinkedHashMap<String, Object>();
        reordered.put("status", "READY");
        reordered.put("revision", 1);
        reordered.put("manifest", "m1");
        Map<String, Object> inputs = Map.ofEntries(
            Map.entry("base", reordered),
            Map.entry("revision", Map.of("manifest", "m1", "revision", 2, "status", "READY")),
            Map.entry("manifest", Map.of("manifest", "m2", "revision", 1, "status", "READY")),
            Map.entry("state", Map.of("manifest", "m1", "revision", 1, "status", "PARTIAL")),
            Map.entry("omitted", Map.of()),
            Map.entry("null", Collections.singletonMap("value", null)),
            Map.entry("decimal", Map.of("value", new BigDecimal("1.00"))),
            Map.entry("integer", Map.of("value", 1)),
            Map.entry("nfc", Map.of("value", "\u00e9")),
            Map.entry("nfd", Map.of("value", "e\u0301")),
            Map.entry("sequence", Map.of("value", List.of(1, 2))),
            Map.entry("reversed", Map.of("value", List.of(2, 1))));
        try (var stream = getClass().getResourceAsStream("/analysis/canonical-hash-vectors.json")) {
            assertNotNull(stream);
            var vectors = new JsonMapper().readTree(stream);
            assertEquals(inputs.size(), vectors.size());
            for (var vector : vectors) {
                String name = vector.path("name").asString();
                var input = inputs.get(name);
                assertNotNull(input, name);
                String canonical = CanonicalHashing.canonicalJson(input);
                assertEquals(vector.path("canonical").asString(), canonical, name);
                assertEquals(vector.path("utf8Hex").asString(),
                    HexFormat.of().formatHex(canonical.getBytes(StandardCharsets.UTF_8)), name);
                assertEquals(vector.path("sha256").asString(), CanonicalHashing.sha256(input), name);
            }
        }
        assertEquals(CanonicalHashing.sha256(reordered),
            CanonicalHashing.sha256(Map.of("manifest", "m1", "revision", 1, "status", "READY")));
    }
}
