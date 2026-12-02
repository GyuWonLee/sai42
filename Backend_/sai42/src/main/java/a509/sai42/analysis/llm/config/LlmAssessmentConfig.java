package a509.sai42.analysis.llm.config;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
/** Registers the LLM assessment settings. The HTTP client bean itself is opt-in (sai42.analysis.llm.enabled). */
@Configuration
@EnableConfigurationProperties({LlmAssessmentProperties.class,GmsExtractionProperties.class})
public class LlmAssessmentConfig {}
