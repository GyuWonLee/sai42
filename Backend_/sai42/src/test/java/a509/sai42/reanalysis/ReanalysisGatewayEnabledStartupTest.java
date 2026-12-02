package a509.sai42.reanalysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import a509.sai42.common.outbox.ReanalysisRequestGateway;
import a509.sai42.reanalysis.adapter.OutboxReanalysisProducerSource;
import a509.sai42.reanalysis.adapter.ReanalysisProducerSource;
import a509.sai42.reanalysis.adapter.ReanalysisRequestGatewayAdapter;

/**
 * 11-14 운영 사고 재발 방지: 재분석 접수 Gateway({@code SAI42_ANALYSIS_REANALYSISGATEWAY_ENABLED=true})를 켠 운영(prod) 프로필로
 * 앱이 뜨는지 본다. 그전에는 {@link ReanalysisProducerSource} 구현 빈이 없어 기동이 실패하고 재시작을 반복했다.
 * 설정은 {@code ProdProfileStartupTest}와 같은 서버 환경 값에 스위치 하나만 더한다.
 */
@SpringBootTest(properties = {
	"JWT_SECRET=prod-startup-test-jwt-secret-0123456789",
	"EMAIL_VERIFICATION_SECRET=prod-startup-test-email-secret-0123456789",
	"FILE_STORAGE_TYPE=s3",
	"S3_BUCKET=prod-startup-test-bucket",
	"AWS_REGION=ap-northeast-2",
	"spring.flyway.locations=classpath:db/migration,classpath:db/testmigration",
	"sai42.analysis.reanalysis-gateway.enabled=true"
})
@ActiveProfiles("prod")
@AutoConfigureMockMvc
@Testcontainers
class ReanalysisGatewayEnabledStartupTest {

	@Container
	static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"));

	@Container
	static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
		.withExposedPorts(6379);

	@DynamicPropertySource
	static void serverEnvironment(DynamicPropertyRegistry registry) {
		registry.add("DB_HOST", POSTGRES::getHost);
		registry.add("DB_PORT", () -> POSTGRES.getMappedPort(5432));
		registry.add("DB_NAME", POSTGRES::getDatabaseName);
		registry.add("DB_USERNAME", POSTGRES::getUsername);
		registry.add("DB_PASSWORD", POSTGRES::getPassword);
		registry.add("FLYWAY_USERNAME", POSTGRES::getUsername);
		registry.add("FLYWAY_PASSWORD", POSTGRES::getPassword);
		registry.add("REDIS_HOST", REDIS::getHost);
		registry.add("REDIS_PORT", () -> REDIS.getMappedPort(6379));
	}

	@Autowired
	MockMvc mockMvc;

	@Autowired
	ApplicationContext context;

	@Test
	void 접수_Gateway를_켜도_기동하고_readiness가_UP이다() throws Exception {
		mockMvc.perform(get("/actuator/health/readiness"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.status").value("UP"));
		assertThat(context.getBean(ReanalysisRequestGateway.class)).isInstanceOf(ReanalysisRequestGatewayAdapter.class);
		assertThat(context.getBean(ReanalysisProducerSource.class)).isInstanceOf(OutboxReanalysisProducerSource.class);
	}
}
