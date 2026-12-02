package a509.sai42;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import a509.sai42.auth.verification.VerificationCodeSender;
import a509.sai42.common.redis.RedisKeyspace;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.membership.DbMembershipQueryService;
import a509.sai42.company.profile.DbCompanyProfileQueryService;

/**
 * 운영(prod 프로필) 기동 확인. backend 병합이 곧 배포이므로, 서버 backend.env에 있는 값(DB·Redis·JWT·S3)과
 * 배포 전 추가를 요청한 값(EMAIL_VERIFICATION_SECRET)만으로 앱이 뜨는지 미리 본다.
 * 운영은 Flyway를 별도 migrate 단계에서 실행하지만, 여기서는 빈 DB에 스키마를 만들려고 앱 기동 시 실행한다.
 * 메일·공공 API 키·CORS 출처는 후속 연동이라 넣지 않는다(없어도 기동돼야 한다).
 * 테스트 클래스패스에는 테스트 전용 엔티티가 있어 db/testmigration도 함께 적용한다(운영 이미지에는 없음).
 */
@SpringBootTest(properties = {
	"JWT_SECRET=prod-startup-test-jwt-secret-0123456789",
	"EMAIL_VERIFICATION_SECRET=prod-startup-test-email-secret-0123456789",
	"FILE_STORAGE_TYPE=s3",
	"S3_BUCKET=prod-startup-test-bucket",
	"AWS_REGION=ap-northeast-2",
	// 테스트 클래스패스의 테스트 전용 엔티티(test_base_entity 등) 테이블. 운영 마이그레이션에는 없다
	"spring.flyway.locations=classpath:db/migration,classpath:db/testmigration"
})
@ActiveProfiles("prod")
@AutoConfigureMockMvc
@Testcontainers
class ProdProfileStartupTest {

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
	VerificationCodeSender verificationCodeSender;

	@Autowired
	RedisKeyspace redisKeyspace;

	@Autowired
	MembershipQueryService membershipQueryService;

	@Autowired
	CompanyProfileQueryService companyProfileQueryService;

	@Test
	void 서버_환경_변수만으로_기동하고_readiness가_UP이다() throws Exception {
		mockMvc.perform(get("/actuator/health/readiness"))
			.andExpect(status().isOk())
			.andExpect(jsonPath("$.status").value("UP"));
	}

	@Test
	void 운영에서는_인증_코드를_응답에_담지_않고_Redis_키는_prod_접두어를_쓴다() {
		assertThat(verificationCodeSender.exposesCode()).isFalse();
		assertThat(redisKeyspace.key("auth:x")).isEqualTo("sai42:prod:v1:auth:x");
		// 다른 모듈이 주입하는 권한 확인은 운영에서도 실제 구현이 있어야 한다(개발용 헤더 덮어쓰기 없음)
		assertThat(membershipQueryService).isInstanceOf(DbMembershipQueryService.class);
		assertThat(companyProfileQueryService).isInstanceOf(DbCompanyProfileQueryService.class);
	}

	@Test
	void 인증_메일_서비스가_없으면_발급은_502다() throws Exception {
		mockMvc.perform(post("/api/v1/auth/email-verifications")
				.contentType("application/json")
				.content("{\"email\":\"sample-4fa98fda@example.invalid\"}"))
			.andExpect(status().isBadGateway())
			.andExpect(jsonPath("$.error.code").value("EXTERNAL_API_UNAVAILABLE"));
	}
}
