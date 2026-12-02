package a509.sai42.analysis.rules;

import java.math.BigDecimal;
import java.util.Map;

/** Immutable calculation settings. Notice-specific weights are separate fixed inputs. */
public record AnalysisRules(String version, String checksum, BigDecimal minComparableRatio,
                            BigDecimal highThreshold, BigDecimal mediumThreshold,
                            Map<String, BigDecimal> relevance) {
    public AnalysisRules {
        relevance = Map.copyOf(relevance);
    }
}
