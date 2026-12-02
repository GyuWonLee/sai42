package a509.sai42.notice.migration;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * BE2 마이그레이션 테스트가 FK 대상으로 쓰는 다른 담당 테이블 행을 최소 필수 컬럼만으로 만든다.
 * BE1 companies·users(V202610271515_01), 공통 api_call(V202610261531_01)의 NOT NULL·CHECK를 따른다.
 */
final class MigrationTestRows {

	private MigrationTestRows() {
	}

	static UUID insertCompany(JdbcTemplate jdbcTemplate) {
		UUID id = UUID.randomUUID();
		// 사업자등록번호는 10자리 숫자이고 UNIQUE다.
		String businessRegistrationNo = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L));
		jdbcTemplate.update("""
				INSERT INTO companies (id, business_registration_no, company_status)
				VALUES (?, ?, 'ACTIVE')
				""", id, businessRegistrationNo);
		return id;
	}

	static UUID insertUser(JdbcTemplate jdbcTemplate) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
				                   account_status, email_verified_at)
				VALUES (?, ?, 'example.com', '테스트 사용자', 'hash', 'USER', 'ACTIVE', now())
				""", id, id + "@example.com");
		return id;
	}

	/** 002 공고(ANNOUNCEMENT) 1건을 만든다. */
	static UUID insertOpportunity(JdbcTemplate jdbcTemplate) {
		UUID opportunityId = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO opportunity (id, source_system, first_seen_at, last_seen_at, record_status, opportunity_kind,
				                         unit_type, source_record_key, source_unit_key)
				VALUES (?, 'G2B', now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
				""", opportunityId, UUID.randomUUID().toString());
		return opportunityId;
	}

	/** 002 공고 1건과 그 DRAFT 버전(003) 1건을 만들고 버전 ID를 돌려준다. */
	static UUID insertRevision(JdbcTemplate jdbcTemplate) {
		UUID opportunityId = insertOpportunity(jdbcTemplate);
		UUID revisionId = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version,
				                                  structure_version, input_hash, canonical_hash, canonical_payload,
				                                  input_source_refs_json, input_components_json, quality_state_json, overall_status,
				                                  current_transition_seq, history_completeness, revision_status)
				VALUES (?, ?, 1, '테스트 공고', '1', 'v1', ?, 'canonical', '{}'::jsonb, '[]'::jsonb, '{"schema":"1","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb,
				        '{"collection_status":"SUCCEEDED","extraction_status":"RUNNING",
				          "normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}'::jsonb,
				        'NOT_READY', 1, 'COMPLETE', 'DRAFT')
				""", revisionId, opportunityId, UUID.randomUUID().toString());
		return revisionId;
	}

	/** 새 공고 버전(003)에 다운로드 전 ACTIVE 문서(006) 1건을 만들고 문서 ID를 돌려준다. */
	static UUID insertDocument(JdbcTemplate jdbcTemplate) {
		UUID documentId = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name,
				                      source_refs_json, download_status, extraction_status, document_status)
				VALUES (?, ?, 'stdNtceDocUrl', 'STANDARD_NOTICE', '공고서.hwp', '[]'::jsonb, 'PENDING', 'NOT_STARTED',
				        'ACTIVE')
				""", documentId, insertRevision(jdbcTemplate));
		return documentId;
	}

	/** 016 발주계획 한 행(NTC-009 이후 036~038·034의 부모 FK). */
	static UUID insertOrderPlan(JdbcTemplate jdbcTemplate) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO order_plan (id, source_system, plan_unified_no, plan_sequence, business_name,
				                        observation_version, source_refs_json)
				VALUES (?, 'G2B', ?, '0', '사업', 1, '[]'::jsonb)
				""", id, id.toString());
		return id;
	}

	static UUID insertApiCall(JdbcTemplate jdbcTemplate) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
				                      mapping_version, policy_version, request_params_json, request_scope_json,
				                      requested_at, call_status, response_availability, response_metadata_json)
				VALUES (?, 'G2B', 'OrderPlanService', 'getOrderPlan', '1', '1', '1', '1', '{}'::jsonb, '{}'::jsonb,
				        now(), 'IN_PROGRESS', 'NOT_STORED', '{}'::jsonb)
				""", id);
		return id;
	}
}
