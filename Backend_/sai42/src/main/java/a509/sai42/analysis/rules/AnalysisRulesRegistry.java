package a509.sai42.analysis.rules;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
public class AnalysisRulesRegistry {
    private static final Map<String, String> EXPECTED_CHECKSUMS = Map.of(
        "task-fit-v1", "97320017233b404be3b91b6fcb5088d542cba6e548fc2ca4bb56b9ecaa5af825",
        // v2: 보통 기준 0.4 -> 0.2. 관련 실적이 일부·간접뿐인 공고도 제외하지 않고 과업 검토로 보인다.
        "task-fit-v2", "b7fa1c81f2e0191f891426fe24bebd9d1e833cc330172cd6b4f1d12749406b12");
    private final Map<String, AnalysisRules> versions;
    private final String activeVersion;

    public AnalysisRulesRegistry(Environment environment) {
        var loaded = new LinkedHashMap<String, AnalysisRules>();
        EXPECTED_CHECKSUMS.forEach((version, expected) -> {
            try {
                byte[] bytes = new ClassPathResource("analysis-rules/" + version + ".json").getContentAsByteArray();
                loaded.put(version, decode(version, expected, bytes));
            } catch (Exception ex) {
                throw new IllegalStateException("Cannot load analysis rules: " + version, ex);
            }
        });
        versions = Map.copyOf(loaded);
        activeVersion = environment.getProperty("be3.analysis.rules-version", "task-fit-v2");
        require(activeVersion); // Fail at startup instead of silently falling back.
    }

    static AnalysisRules decode(String version, String expected, byte[] bytes) throws Exception {
        String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        if (!actual.equals(expected)) throw new IllegalStateException("Analysis rules checksum mismatch: " + version);
        var node = new JsonMapper().readTree(bytes);
        if (!version.equals(node.path("version").asText())) throw new IllegalStateException("Rules version mismatch");
        var relevance = new LinkedHashMap<String, BigDecimal>();
        for (String key : new String[]{"DIRECT", "PARTIAL", "INDIRECT", "NO_EVIDENCE"}) {
            var value = node.path("relevance").path(key);
            if (!value.isNumber()) throw new IllegalStateException("Invalid relevance setting: " + key);
            relevance.put(key, number(value));
        }
        // These are categorical calculation values, never raw LLM/reranker scores.
        if (relevance.get("NO_EVIDENCE").signum() != 0
            || relevance.get("DIRECT").compareTo(relevance.get("PARTIAL")) <= 0
            || relevance.get("PARTIAL").compareTo(relevance.get("INDIRECT")) <= 0
            || relevance.get("INDIRECT").signum() <= 0) {
            throw new IllegalStateException("Invalid categorical relevance settings");
        }
        BigDecimal ratio = number(node.path("minComparableRatio"));
        BigDecimal high = number(node.path("highThreshold"));
        BigDecimal medium = number(node.path("mediumThreshold"));
        if (ratio.signum() <= 0 || high.compareTo(medium) <= 0) throw new IllegalStateException("Invalid thresholds");
        return new AnalysisRules(version, actual, ratio, high, medium, relevance);
    }

    private static BigDecimal number(tools.jackson.databind.JsonNode node) {
        if (!node.isNumber()) throw new IllegalStateException("Missing numeric rules setting");
        BigDecimal value = new BigDecimal(node.asText());
        if (value.signum() < 0 || value.compareTo(BigDecimal.ONE) > 0) throw new IllegalStateException("Setting outside [0,1]");
        return value;
    }

    public AnalysisRules active() { return require(activeVersion); }

    public AnalysisRules require(String version) {
        AnalysisRules rules = version == null ? null : versions.get(version);
        if (rules == null) throw new IllegalArgumentException("Unknown analysis rules version: " + version);
        return rules;
    }
}
