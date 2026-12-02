package a509.sai42.company.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.outbox.OutboxSupport;
import a509.sai42.common.outbox.ReanalysisRequest.ChangedResource;
import a509.sai42.common.outbox.ReanalysisRequestGateway;
import a509.sai42.reanalysis.adapter.ReanalysisRequestGatewayAdapter;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.Producer;
import a509.sai42.reanalysis.api.ReanalysisRequestService;
import a509.sai42.support.PublicationRegressionFixture;
import tools.jackson.databind.json.JsonMapper;

/**
 * 체크리스트 §7: 관심 기술 분야가 있는 `company` 138의 정상 대상 작업 생성과 이전 프로필 세대.
 * 관심 범위 조회는 DB의 모든 신청 단위를 훑고 미분류가 하나라도 있으면 "분류 미준비"로 거절하므로, 공유 테스트 DB가 아니라
 * 이 클래스 전용 컨테이너(새 DB)에서 분류된 신청 단위만 두고 검증한다.
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(CompanyInterestScopeDeliveryTest.IsolatedContainers.class)
class CompanyInterestScopeDeliveryTest {

	private static final Instant T = Instant.parse("2026-11-08T08:00:00Z");
	private static final String TEST_AI = "00000000-0000-4000-8000-0000000000f1";

	/** 공용 TestcontainersConfiguration과 다른 설정이라 별도 컨텍스트·별도 DB가 된다. */
	@TestConfiguration(proxyBeanMethods = false)
	static class IsolatedContainers {
		@Bean
		@ServiceConnection
		PostgreSQLContainer isolatedPostgres() {
			return new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"));
		}

		@Bean
		@ServiceConnection(name = "redis")
		GenericContainer<?> isolatedRedis() {
			return new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);
		}
	}

	@Autowired OutboxSupport support;
	@Autowired JsonMapper jsonMapper;
	@Autowired CompanyOutboxWriter writer;
	@Autowired ReanalysisRequestService requests;
	@Autowired TransactionTemplate tx;
	@Autowired PlatformTransactionManager txManager;
	@Autowired JdbcTemplate jdbc;

	@Test
	void 관심_분야와_맞는_분류된_신청_단위만_대상이_되고_이전_프로필_세대_이벤트는_작업_없이_닫힌다() {
		var fixture = new PublicationRegressionFixture(jdbc, tx);
		// 이 DB의 신청 단위는 모두 분류한다(관심 TEST_AI 하나, 다른 분야 하나)
		UUID matchingUnit = classifiedUnit(fixture, "TEST_AI");
		UUID otherUnit = classifiedUnit(fixture, "TEST_DATA");

		UUID company = fixture.company();
		UUID first = fixture.profile(company, "COMPANY_SHARED");
		UUID user = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
		// COMPANY_SHARED 분석 대상 기업: 연결 회원(관리자)이 있어야 `reanalysis` 접수가 기업 자격을 통과한다
		jdbc.update("INSERT INTO company_members(id,user_id,company_id,company_role,connection_status,joined_at) VALUES(?,?,?,'ADMIN','CONNECTED',now())",
			UUID.randomUUID(), user, company);
		jdbc.update("INSERT INTO company_interest_fields(company_id,business_field_id,selected_at,selected_by_user_id) VALUES(?,?::uuid,now(),?)",
			company, TEST_AI, user);

		UUID dispatch = record(company, first, 1L, "ADDED");
		dispatcher().dispatch();
		Map<String, Object> row = row(dispatch);
		assertThat(row).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "CREATED");
		UUID job = (UUID) row.get("analysis_job_id");
		assertThat(jdbc.queryForList("SELECT opportunity_id FROM analysis_job_items WHERE analysis_job_id=?", UUID.class, job))
			.containsExactly(matchingUnit).doesNotContain(otherUnit);
		assertThat(jdbc.queryForObject("SELECT target_profile_version FROM analysis_job_items WHERE analysis_job_id=?", Long.class, job))
			.isEqualTo(1L);

		// 이전 세대: 버전 2가 확정된 뒤 늦게 도착한 버전 1 이벤트는 작업 없이 STALE_IGNORED로 닫힌다
		UUID second = fixture.profile(company, "COMPANY_SHARED");
		UUID late = record(company, first, 1L, "MODIFIED");
		dispatcher().dispatch();
		long jobsBefore = jdbc.queryForObject("SELECT count(*) FROM analysis_jobs WHERE company_id=?", Long.class, company);
		assertThat(row(late)).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "STALE_IGNORED");
		// 새 작업을 만들지 않고, 작업 ID가 있으면 이미 있는 작업을 가리킨다
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_jobs WHERE company_id=?", Long.class, company)).isEqualTo(jobsBefore);
		Object staleJob = row(late).get("analysis_job_id");
		if (staleJob != null) assertThat(staleJob).isEqualTo(job);
		// 최신 버전 2 이벤트: 첫 작업 항목이 아직 대기 중이면 새 작업 대신 그 작업에 합쳐진다(MERGED)
		UUID current = record(company, second, 2L, "MODIFIED");
		dispatcher().dispatch();
		Map<String, Object> currentRow = row(current);
		assertThat(currentRow).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "MERGED");
		assertThat(jdbc.queryForObject("SELECT count(*) FROM analysis_jobs WHERE company_id=?", Long.class, company)).isEqualTo(jobsBefore);
		assertThat(jdbc.queryForList("""
			SELECT i.target_profile_version FROM analysis_job_items i WHERE i.analysis_job_id=? AND i.opportunity_id=?""",
			Long.class, currentRow.get("analysis_job_id"), matchingUnit)).containsExactly(2L);
	}

	// ---- 도우미 ----

	private UUID classifiedUnit(PublicationRegressionFixture fixture, String code) {
		UUID parent = fixture.revision(null);
		UUID unitRevision = fixture.revision(parent);
		jdbc.update("""
			INSERT INTO opportunity_classifications(id,opportunity_revision_id,scope_status,business_field_codes_json,classification_reason,
			    basis_refs_json,rules_version,canonical_path)
			VALUES(?,?,'IN_SERVICE_SCOPE',jsonb_build_array(jsonb_build_object('code',?::text)),'fixture','[]',
			    'scope-rules/v1+tech-fields/V202611031500_02','/classification')""", UUID.randomUUID(), unitRevision, code);
		// 관심 범위 후보는 신청 단위뿐이라 부모 공고 버전은 분류하지 않는다
		return jdbc.queryForObject("SELECT opportunity_id FROM opportunity_revision WHERE id=?", UUID.class, unitRevision);
	}

	private UUID record(UUID company, UUID profile, long version, String changeType) {
		return tx.execute(s -> writer.record(new CompanyOutboxWriter.Event("company.profile.changed.v1", company,
			DataBasis.COMPANY_SHARED, "COMPANY_PROFILE_CHANGED", changeType,
			new ChangedResource("COMPANY_PROFILE", profile.toString(), version), null, version, T)));
	}

	private CompanyOutboxDispatcher dispatcher() {
		ReanalysisRequestGatewayAdapter adapter = new ReanalysisRequestGatewayAdapter(requests, id -> Producer.BE1);
		TransactionTemplate requiresNew = new TransactionTemplate(txManager);
		requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		ReanalysisRequestGateway gateway = (request, originalJson) -> requiresNew.execute(st -> adapter.submit(request, originalJson));
		return new CompanyOutboxDispatcher(support,
			new StaticListableBeanFactory(Map.of("gateway", gateway)).getBeanProvider(ReanalysisRequestGateway.class), jsonMapper);
	}

	private Map<String, Object> row(UUID id) {
		return jdbc.queryForMap("SELECT * FROM company_outbox_events WHERE id = ?", id);
	}
}
