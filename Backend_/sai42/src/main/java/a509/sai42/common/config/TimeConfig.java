package a509.sai42.common.config;

import java.time.Clock;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 시각은 UTC로 저장한다. 테스트에서 고정 시각으로 바꿀 수 있도록 Clock을 빈으로 둔다.
 */
@Configuration(proxyBeanMethods = false)
public class TimeConfig {

	@Bean
	Clock clock() {
		return Clock.systemUTC();
	}
}
