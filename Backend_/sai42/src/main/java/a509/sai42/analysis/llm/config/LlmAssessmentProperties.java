package a509.sai42.analysis.llm.config;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
/**
 * LLM assessment provider settings (sai42.analysis.llm). Disabled by default; when enabled the real endpoint,
 * credential and model must be present. No value here implies the provider contract is confirmed.
 *
 * @param model            exact identifier the provider reports back (for example a dated snapshot id); the execution
 *                         manifest is compared with the reported model by equality, so an alias that resolves to a
 *                         different reported name rejects every response
 * @param maxRequestChars  hard cap on prompt characters per call (budget, no silent truncation)
 * @param maxOutputTokens  provider output limit; a "length" finish is a TRUNCATED failure
 */
@ConfigurationProperties(prefix="sai42.analysis.llm")
public record LlmAssessmentProperties(boolean enabled,String baseUrl,String path,String apiKey,String model,Duration timeout,
                                      int maxOutputTokens,int maxRequestChars,int maxQueries,int maxCandidatesPerQuery,String provider) {
    public LlmAssessmentProperties {
        path=path==null || path.isBlank()?"/v1/chat/completions":path;
        timeout=timeout==null?Duration.ofSeconds(60):timeout;
        provider=provider==null || provider.isBlank()?"GMS":provider;
        if(maxOutputTokens<=0) maxOutputTokens=4096;
        if(maxRequestChars<=0) maxRequestChars=120_000;
        if(maxQueries<=0) maxQueries=20;
        if(maxCandidatesPerQuery<=0) maxCandidatesPerQuery=20;
        if(enabled && (blank(baseUrl) || blank(apiKey) || blank(model)))
            throw new IllegalStateException("sai42.analysis.llm.enabled=true requires base-url, api-key and model");
        if(timeout.isNegative() || timeout.isZero()) throw new IllegalStateException("sai42.analysis.llm.timeout must be positive");
    }
    private static boolean blank(String value) { return value==null || value.isBlank(); }
}
