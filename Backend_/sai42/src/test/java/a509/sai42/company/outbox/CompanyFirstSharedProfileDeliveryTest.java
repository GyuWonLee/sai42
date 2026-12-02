package a509.sai42.company.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.outbox.ReanalysisRequest.ChangedResource;
import a509.sai42.common.outbox.OutboxSupport;
import a509.sai42.common.outbox.ReanalysisRequestGateway;
import a509.sai42.reanalysis.adapter.ReanalysisRequestGatewayAdapter;
import a509.sai42.reanalysis.api.ReanalysisRequestCommand.Producer;
import a509.sai42.reanalysis.api.ReanalysisRequestService;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.json.JsonMapper;

/**
 * 체크리스트 §7: `company` 최초 공유판 138({@code COMPANY_PROFILE_CHANGED}·{@code ADDED}·{@code COMPANY_SHARED}) → `company` 발송기 →
 * `reanalysis` 접수 어댑터(운영과 같은 REQUIRES_NEW) → 136·111 → 138 전달 결과.
 * <ul>
 *   <li>관심 분야가 없으면 정상 0건: {@code CREATED} + 작업 ID, 작업은 대상 0건 즉시 {@code SUCCEEDED}</li>
 *   <li>같은 요청 재전달: 같은 작업의 {@code DUPLICATE}, 136·111 추가 없음</li>
 *   <li>`reanalysis`가 거절한 본문: 136·111 없이 138은 재시도 대기(QUEUED, 시도 1)</li>
 * </ul>
 * 이 경로는 작업 ID가 있는 응답만 쓰므로 `company` 발송기의 OBSERVED 허용 처리와 관계없다.
 */
@IntegrationTest
class CompanyFirstSharedProfileDeliveryTest {

	private static final Instant T = Instant.parse("2026-11-08T05:00:00Z");

	@Autowired OutboxSupport support;
	@Autowired JsonMapper jsonMapper;
	@Autowired CompanyOutboxWriter writer;
	@Autowired ReanalysisRequestService requests;
	@Autowired TransactionTemplate tx;
	@Autowired PlatformTransactionManager txManager;
	@Autowired JdbcTemplate jdbc;

	UUID company;
	UUID profile;

	@BeforeEach
	void setUp() {
		// 다른 테스트가 남긴 대기 행이 이번 선점에 끼지 않게 미룬다
		jdbc.update("UPDATE company_outbox_events SET next_retry_at = now() + interval '1 day' WHERE delivery_status = 'QUEUED'");
		company = UUID.randomUUID();
		profile = UUID.randomUUID();
		jdbc.update("INSERT INTO companies(id,business_registration_no,company_status) VALUES(?,?,'ACTIVE')", company,
			Long.toString(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L)));
		jdbc.update("""
			INSERT INTO company_profile_revisions(id,company_id,revision_no,schema_version,profile_status,profile_hash,
			    features_json,frozen_inputs_json,generation_policy_version,basis_at,finalized_at,change_reason,data_basis)
			VALUES(?,?,1,'v1','FINALIZED',?,'{"schema_version":1,"collection_state":{}}','{}','profile/v1',now(),now(),'TEST','COMPANY_SHARED')
			""", profile, company, "a".repeat(64));
	}

	@Test
	void 관심_분야가_없는_최초_공유판은_대상_0건_작업으로_접수되고_재전달은_같은_작업이다() {
		UUID dispatch = firstSharedProfile();
		dispatcher().dispatch();

		Map<String, Object> row = row(dispatch);
		assertThat(row).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "CREATED");
		UUID job = (UUID) row.get("analysis_job_id");
		assertThat(job).isNotNull();
		assertThat(jdbc.queryForMap("""
			SELECT job_status,company_id,data_basis,trigger_type,affected_notice_count,completed_at IS NOT NULL AS done
			FROM analysis_jobs WHERE id=?""", job))
			.containsEntry("job_status", "SUCCEEDED").containsEntry("company_id", company).containsEntry("data_basis", "COMPANY_SHARED")
			.containsEntry("trigger_type", "COMPANY_PROFILE_CHANGED").containsEntry("affected_notice_count", 0).containsEntry("done", true);
		assertThat(count("SELECT count(*) FROM analysis_job_items WHERE analysis_job_id=?", job)).isZero();
		assertThat(jdbc.queryForMap("""
			SELECT disposition,analysis_job_id,producer FROM analysis_job_dispatches WHERE dispatch_request_id=?""", dispatch))
			.containsEntry("disposition", "CREATED").containsEntry("analysis_job_id", job).containsEntry("producer", "BE1");

		// 발송 결과 기록 전 장애 등으로 같은 행을 다시 보내면 같은 작업의 DUPLICATE
		jdbc.update("""
			UPDATE company_outbox_events SET delivery_status='QUEUED',disposition=NULL,analysis_job_id=NULL,delivered_at=NULL,
			    next_retry_at=NULL WHERE id=?""", dispatch);
		dispatcher().dispatch();
		assertThat(row(dispatch)).containsEntry("delivery_status", "DELIVERED").containsEntry("disposition", "DUPLICATE")
			.containsEntry("analysis_job_id", job);
		assertThat(count("SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id=?", dispatch)).isEqualTo(1L);
		assertThat(count("SELECT count(*) FROM analysis_jobs WHERE company_id=?", company)).isEqualTo(1L);
	}

	@Test
	void 접수_어댑터가_거절한_본문은_접수_기록_없이_138이_재시도_대기로_남는다() {
		UUID dispatch = firstSharedProfile();
		// 비정규 UUID 표기의 변경 자원(접수 어댑터가 거절)
		jdbc.update("""
			UPDATE company_outbox_events SET payload_json=jsonb_set(payload_json,'{changedResource,id}',to_jsonb(upper(aggregate_id::text)))
			WHERE id=?""", dispatch);
		dispatcher().dispatch();

		assertThat(row(dispatch)).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 1)
			.containsEntry("analysis_job_id", null);
		assertThat(row(dispatch).get("last_error").toString()).contains("Non-canonical changedResource.id");
		assertThat(count("SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id=?", dispatch)).isZero();
		assertThat(count("SELECT count(*) FROM analysis_jobs WHERE company_id=?", company)).isZero();
	}

	/**
	 * 미준비: 관심 기술 분야가 있으면 `notice`가 관심 범위 신청 단위를 고르는데, 분류되지 않은 현재 버전이 하나라도 있으면 "분류 미준비"로
	 * 접수 자체를 거절한다(정상 0건이 아님). `reanalysis`는 136·111을 남기지 않고 138은 재시도 대기로 남는다.
	 */
	@Test
	void 관심_분야가_있는데_공고_분류가_미준비면_작업_없이_138이_재시도_대기로_남는다() {
		UUID user = UUID.randomUUID(), unit = UUID.randomUUID();
		jdbc.update("""
			INSERT INTO users(id,email_normalized,email_domain,display_name,password_hash,service_role,account_status,email_verified_at)
			VALUES(?,?,'example.test','Fixture','not-a-password','USER','ACTIVE',now())""", user, user + "@example.test");
		jdbc.update("""
			INSERT INTO company_interest_fields(company_id,business_field_id,selected_at,selected_by_user_id)
			VALUES(?,'00000000-0000-4000-8000-0000000000f1',now(),?)""", company, user);
		// 분류 전 신청 단위 현재 버전(관심 범위 후보)
		jdbc.update("""
			INSERT INTO opportunity(id,source_system,source_record_key,first_seen_at,last_seen_at,record_status,opportunity_kind,unit_type,source_unit_key)
			VALUES(?,'G2B',?,now(),now(),'ACTIVE','PROCUREMENT','APPLICATION_UNIT','unit')""", unit, "UNCLS-" + unit);
		jdbc.update("""
			INSERT INTO opportunity_revision(id,opportunity_id,revision_no,notice_title,schema_version,structure_version,input_hash,canonical_hash,
			    canonical_payload,input_source_refs_json,quality_state_json,overall_status,current_transition_seq,history_completeness,
			    revision_status,finalized_at,input_components_json)
			VALUES(?,?,1,'Unclassified','v1','notice-structure/v1',?,?,'{}','[]',
			    '{"collection_status":"SUCCEEDED","extraction_status":"SUCCEEDED","normalization_status":"SUCCEEDED","review_status":"APPROVED"}',
			    'READY',1,'COMPLETE','FINALIZED',now(),
			    '{"schema":"v1","components":{"list_item":{"status":"EMPTY","content_sha256":null},"basis_amount":{"status":"EMPTY","content_sha256":null},"license_limit":{"status":"EMPTY","content_sha256":null},"participation_region":{"status":"EMPTY","content_sha256":null}}}')
			""", UUID.randomUUID(), unit, "in-" + unit, "cn-" + unit);

		UUID dispatch = firstSharedProfile();
		try {
			dispatcher().dispatch();
		} finally {
			// 공유 테스트 DB의 다른 관심 범위 조회에 미분류 후보로 남지 않게 한다
			jdbc.update("UPDATE opportunity SET record_status='CANCELLED' WHERE id=?", unit);
		}

		// 접수 어댑터 매핑: 분류 미준비는 공용 미준비라 시도 횟수를 세지 않고 QUEUED로 기다린다(FAILED로 끝나지 않음)
		assertThat(row(dispatch)).containsEntry("delivery_status", "QUEUED").containsEntry("attempt_count", 0)
			.containsEntry("analysis_job_id", null);
		assertThat(row(dispatch).get("last_error").toString()).contains("CLASSIFICATION_NOT_READY");
		assertThat(count("SELECT count(*) FROM analysis_job_dispatches WHERE dispatch_request_id=?", dispatch)).isZero();
		assertThat(count("SELECT count(*) FROM analysis_jobs WHERE company_id=?", company)).isZero();
	}

	// ---- 도우미 ----

	/** ProfileChangeOutbox가 첫 COMPANY_SHARED 확정 버전에 남기는 것과 같은 138 행. */
	private UUID firstSharedProfile() {
		return tx.execute(s -> writer.record(new CompanyOutboxWriter.Event("company.profile.changed.v1", company,
			DataBasis.COMPANY_SHARED, "COMPANY_PROFILE_CHANGED", "ADDED",
			new ChangedResource("COMPANY_PROFILE", profile.toString(), 1L), null, 1L, T)));
	}

	/** 운영 어댑터는 REQUIRES_NEW 프록시다. 같은 경계를 직접 감싼다. */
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

	private long count(String sql, Object... args) {
		return jdbc.queryForObject(sql, Long.class, args);
	}
}
