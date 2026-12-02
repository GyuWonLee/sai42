package a509.sai42.common.logging;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(LoggingConfig.MaskProperties.class)
public class LoggingConfig {

	// 기본 목록에 설정값(sai42.logging.mask.*)을 더한다. 새 외부 API 키 이름은 설정에 추가한다.
	@Bean
	SensitiveDataMasker sensitiveDataMasker(MaskProperties properties) {
		return new SensitiveDataMasker(
			merge(SensitiveDataMasker.DEFAULT_QUERY_PARAMS, properties.additionalQueryParams()),
			merge(SensitiveDataMasker.DEFAULT_HEADERS, properties.additionalHeaders()));
	}

	private static List<String> merge(List<String> defaults, List<String> additional) {
		List<String> merged = new ArrayList<>(defaults);
		merged.addAll(additional);
		return merged;
	}

	@ConfigurationProperties(prefix = "sai42.logging.mask")
	record MaskProperties(List<String> additionalQueryParams, List<String> additionalHeaders) {

		MaskProperties {
			additionalQueryParams = additionalQueryParams == null ? List.of() : List.copyOf(additionalQueryParams);
			additionalHeaders = additionalHeaders == null ? List.of() : List.copyOf(additionalHeaders);
		}
	}
}
