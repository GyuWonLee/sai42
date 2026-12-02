package a509.sai42.common.outbox;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

import a509.sai42.common.logging.SensitiveDataMasker;

/**
 * 모듈별 OutboxDispatcher가 공통으로 쓰는 의존성 묶음. 하위 클래스 생성자를 단순하게 유지한다.
 */
@Component
@EnableConfigurationProperties(OutboxProperties.class)
public record OutboxSupport(
	JdbcTemplate jdbcTemplate,
	PlatformTransactionManager transactionManager,
	OutboxProperties properties,
	SensitiveDataMasker masker,
	Clock clock
) {
}
