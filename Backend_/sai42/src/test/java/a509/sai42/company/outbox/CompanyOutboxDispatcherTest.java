package a509.sai42.company.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.outbox.OutboxSupport;
import a509.sai42.common.outbox.OutboxDelivery;
import a509.sai42.common.outbox.ReanalysisRequest;
import a509.sai42.common.outbox.ReanalysisRequestGateway;
import a509.sai42.company.CompanyRepository;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * `company` outbox 발송기. 재분석 접수 연결부는 가짜 구현으로 바꿔 끼운다.
 */
@IntegrationTest
class CompanyOutboxDispatcherTest {

	@Autowired
	OutboxSupport support;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	CompanyRepository companies;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactionTemplate;

	private UUID companyId;

	@BeforeEach
	void setUp() {
		companyId = createCompany();
		// 다른 테스트가 남긴 대기 행이 이번 선점(오래된 순 20건)에 끼지 않게 미룬다
		jdbc.update("""
			UPDATE company_outbox_events SET next_retry_at = now() + interval '1 day'
			WHERE delivery_status = 'QUEUED' AND company_id <> ?
			""", companyId);
	}

	@Test
	void 접수되면_DELIVERED와_작업_ID를_남기고_요청_본문과_원문을_그대로_넘긴다() {
		UUID dispatch = insertQueued("[]");
		UUID jobId = UUID.randomUUID();

		List<ReanalysisRequest> received = new ArrayList<>();
		List<String> originals = new ArrayList<>();

		dispatcher((request, originalJson) -> {
			received.add(request);
			originals.add(originalJson);
			return new OutboxDelivery(jobId, "CREATED");
		}).dispatch();

		assertThat(row(dispatch)).containsEntry("delivery_status", "DELIVERED")
			.containsEntry("analysis_job_id", jobId).containsEntry("disposition", "CREATED");
		ReanalysisRequest request = received.getFirst();
		assertThat(request.dispatchRequestId()).isEqualTo(dispatch);
		assertThat(request.companyId()).isEqualTo(companyId);
		assertThat(request.trigger()).isEqualTo("COMPANY_PROFILE_CHANGED");
		assertThat(request.changeType()).isEqualTo("MODIFIED");
		assertThat(request.changedResource().type()).isEqualTo("COMPANY_PROFILE");
		assertThat(request.changedResource().version()).isEqualTo(3L);
		assertThat(request.sourceVersions().companyProfileVersion()).isEqualTo(3L);
		assertThat(request.affectedNoticeIds()).isEmpty();
		assertThat(request.requestedAt()).isNotNull();
		assertThat(originals.getFirst()).isEqualTo(jdbc.queryForObject(
			"SELECT payload_json::text FROM company_outbox_events WHERE id = ?", String.class, dispatch));
	}

	@Test
	void 최신_상태로_대체되어_무시되면_작업_ID_없이도_DELIVERED로_닫는다() {
		UUID dispatch = insertQueued("[]");

		dispatcher((request, originalJson) -> new OutboxDelivery(null, "STALE_IGNORED")).dispatch();

		Map<String, Object> delivered = row(dispatch);
		assertThat(delivered).containsEntry("delivery_status", "DELIVERED")
			.containsEntry("disposition", "STALE_IGNORED");
		assertThat(delivered.get("analysis_job_id")).isNull();
	}

	@Test
	void 영향_공고_미지정은_빈_목록으로_바꾸지_않고_원문도_그대로다() {
		UUID dispatch = insertQueued("null");
		List<ReanalysisRequest> received = new ArrayList<>();
		List<String> originals = new ArrayList<>();

		dispatcher((request, originalJson) -> {
			received.add(request);
			originals.add(originalJson);
			return new OutboxDelivery(UUID.randomUUID(), "CREATED");
		}).dispatch();

		assertThat(row(dispatch)).containsEntry("delivery_status", "DELIVERED");
		assertThat(received.getFirst().affectedNoticeIds()).isNull();
		assertThat(originals.getFirst()).contains("\"affectedNoticeIds\": null");
	}

	@Test
	void 접수에_실패하면_재시도_대기로_둔다() {
		UUID dispatch = insertQueued();

		dispatcher((request, originalJson) -> {
			throw new IllegalStateException("재분석 접수 실패");
		}).dispatch();

		Map<String, Object> row = row(dispatch);
		assertThat(row).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 1);
		assertThat(row.get("next_retry_at")).isNotNull();
		assertThat(row.get("last_error").toString()).contains("재분석 접수 실패");
	}

	@Test
	void 접수_연결부가_없으면_선점하지_않고_QUEUED와_시도_0을_유지한다() {
		UUID dispatch = insertQueued();

		dispatcher(null).dispatch();

		assertThat(row(dispatch)).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 0)
			.containsEntry("lease_token", null);
	}

	// gateway가 null이면 재분석 접수 빈이 없는 상태
	private CompanyOutboxDispatcher dispatcher(ReanalysisRequestGateway gateway) {
		StaticListableBeanFactory beans = gateway == null ? new StaticListableBeanFactory()
			: new StaticListableBeanFactory(Map.of("gateway", gateway));
		return new CompanyOutboxDispatcher(support, beans.getBeanProvider(ReanalysisRequestGateway.class), jsonMapper);
	}

	private UUID insertQueued() {
		return insertQueued("[]");
	}

	// ProfileChangeOutbox와 같은 모양의 요청 본문(10.1). affectedNoticeIds는 JSON 그대로(예: [], null)
	private UUID insertQueued(String affectedNoticeIds) {
		UUID id = IdGenerator.newId();
		UUID revisionId = UUID.randomUUID();
		String payload = """
			{"dispatchRequestId":"%1$s","companyId":"%2$s","dataBasis":"COMPANY_SHARED",
			 "trigger":"COMPANY_PROFILE_CHANGED","changeType":"MODIFIED",
			 "changedResource":{"type":"COMPANY_PROFILE","id":"%3$s","version":3},
			 "sourceVersions":{"companyProfileVersion":3,"noticeVersionId":null,"noticeVersionNo":null},
			 "affectedNoticeIds":%4$s,"requestedAt":"2026-11-01T09:00:00Z"}
			""".formatted(id, companyId, revisionId, affectedNoticeIds);
		jdbc.update("""
			INSERT INTO company_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, company_id,
			    data_basis, trigger_type, change_type, source_profile_version, payload_json, occurred_at)
			VALUES (?, 'BE1', 'company.profile.changed.v1', 'COMPANY_PROFILE', ?, ?, 'COMPANY_SHARED',
			        'COMPANY_PROFILE_CHANGED', 'MODIFIED', 3, CAST(? AS jsonb), now())
			""", id, revisionId, companyId, payload);
		return id;
	}

	private Map<String, Object> row(UUID id) {
		return jdbc.queryForMap("""
			SELECT delivery_status, analysis_job_id, disposition, attempt_count, next_retry_at, last_error, lease_token
			FROM company_outbox_events WHERE id = ?
			""", id);
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactionTemplate.executeWithoutResult(status -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}
