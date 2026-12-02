package a509.sai42.common.config;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.auditing.DateTimeProvider;
import org.springframework.data.jpa.repository.config.EnableJpaAuditing;

/**
 * created_at·updated_at을 Clock 기준 Instant(UTC)로 채운다.
 */
@Configuration(proxyBeanMethods = false)
@EnableJpaAuditing(dateTimeProviderRef = "auditingDateTimeProvider")
public class JpaConfig {

	@Bean
	DateTimeProvider auditingDateTimeProvider(Clock clock) {
		// PostgreSQL timestamptz는 마이크로초까지 저장하므로 메모리 값과 DB 값이 같도록 맞춘다.
		return () -> Optional.of(Instant.now(clock).truncatedTo(ChronoUnit.MICROS));
	}
}
