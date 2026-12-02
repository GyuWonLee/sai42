package a509.sai42.company.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.support.IntegrationTest;

/**
 * 기업 수집 테이블(001·044~049)의 DB 제약을 확인한다.
 * 단순 공백 CHECK·단순 FK는 테이블 생성 확인으로 대신하고, 틀리기 쉬운 제약만 개별로 검사한다.
 */
@IntegrationTest
class Be1CollectionSchemaTest {

	private static final String CHECKPOINT = "{\"schema_version\":1,\"position\":{\"mode\":\"PAGE\",\"next_page_no\":1}}";
	private static final String CRITERIA = "{\"schema_version\":1,\"stop_rule\":\"DOCUMENTED_EMPTY_PAGE\"}";
	private static final String EVIDENCE = "{\"schema_version\":1,\"unresolved_record_count\":0}";

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 수집_테이블이_모두_생성된다() {
		List<String> tables = jdbc.queryForList("""
				SELECT table_name FROM information_schema.tables
				WHERE table_schema = current_schema() AND table_name IN
				      ('dart_corporation_index', 'company_verifications', 'company_external_identifiers',
				       'company_source_connections', 'external_api_sync_jobs', 'company_match_candidates',
				       'source_observations')
				""", String.class);

		assertThat(tables).hasSize(7);
	}

	// 041 → 047

	@Test
	void api_call의_수집_작업_ID는_실제_작업만_가리킨다() {
		UUID job = insertNoticeJob(uniqueKey());
		insertApiCall(job);

		assertRejected(() -> insertApiCall(UUID.randomUUID()), "fk_api_call_sync_job");
	}

	// 047

	@Test
	void 기업_수집은_원천_연결이_필수이고_공고_수집은_연결이_없어야_한다() {
		UUID connection = insertConnection(insertCompany());

		insertJob("COMPANY", connection, uniqueKey());
		assertRejected(() -> insertJob("COMPANY", null, uniqueKey()), "ck_sync_jobs_company_connection");
		assertRejected(() -> insertJob("NOTICE", connection, uniqueKey()), "ck_sync_jobs_notice_no_connection");
		assertRejected(() -> insertJob("OTHER", null, uniqueKey()), "d_external_api_sync_jobs_job_type");
	}

	@Test
	void 같은_멱등_키로_작업을_두_번_만들_수_없다() {
		String key = uniqueKey();
		insertNoticeJob(key);

		assertRejected(() -> insertNoticeJob(key), "uq_external_api_sync_jobs_idempotency_key");
	}

	@Test
	void 점유_필드는_함께_있거나_함께_없다() {
		UUID job = insertNoticeJob(uniqueKey());

		jdbc.update("""
				UPDATE external_api_sync_jobs
				SET job_status = 'PROCESSING', attempt_count = 1, lease_owner = 'worker-1', lease_token = ?,
				    lease_expires_at = now() + interval '2 minutes'
				WHERE id = ?
				""", UUID.randomUUID(), job);
		assertRejected(() -> jdbc.update("UPDATE external_api_sync_jobs SET lease_token = NULL WHERE id = ?", job),
			"ck_sync_jobs_lease_token");
		assertRejected(() -> jdbc.update("UPDATE external_api_sync_jobs SET lease_owner = NULL WHERE id = ?", job),
			"ck_sync_jobs_lease_owner");
	}

	@Test
	void 성공은_수집_완료와_완료_근거가_함께_있어야_한다() {
		UUID job = insertNoticeJob(uniqueKey());

		assertRejected(() -> jdbc.update(
			"UPDATE external_api_sync_jobs SET job_status = 'SUCCEEDED' WHERE id = ?", job),
			"ck_sync_jobs_succeeded_complete");
		assertRejected(() -> jdbc.update(
			"UPDATE external_api_sync_jobs SET job_status = 'SUCCEEDED', collection_complete = true WHERE id = ?", job),
			"ck_sync_jobs_complete_has_evidence");

		jdbc.update("""
				UPDATE external_api_sync_jobs
				SET job_status = 'SUCCEEDED', collection_complete = true, completion_evidence_json = ?::jsonb,
				    started_at = GREATEST(now(), requested_at), completed_at = GREATEST(now(), requested_at)
				WHERE id = ?
				""", EVIDENCE, job);
	}

	@Test
	void 시작된_시도_수는_최대_시도_수를_넘을_수_없다() {
		UUID job = insertNoticeJob(uniqueKey());

		assertRejected(() -> jdbc.update("UPDATE external_api_sync_jobs SET attempt_count = 4 WHERE id = ?", job),
			"ck_sync_jobs_attempts_within_max");
	}

	@Test
	void 수집_JSON은_schema_version_1인_객체만_받고_세부_구조는_DTO가_검사한다() {
		assertThat(envelope("{\"schema_version\":1}")).isTrue();
		assertThat(envelope("{\"schema_version\":1,\"anything\":[1,2]}")).isTrue();
		assertThat(envelope("{\"schema_version\":\"1\"}")).isFalse();
		assertThat(envelope("{\"schema_version\":1.0}")).isFalse();
		assertThat(envelope("{\"schema_version\":2}")).isFalse();
		assertThat(envelope("{}")).isFalse();
		assertThat(envelope("[]")).isFalse();

		String key = uniqueKey();
		assertRejected(() -> jdbc.update("""
				INSERT INTO external_api_sync_jobs (id, job_type, source_system, domain_code, scope_json, idempotency_key,
				                                    job_status, attempt_count, max_attempts, requested_at,
				                                    collection_complete, checkpoint_json, completion_criteria_json)
				VALUES (?, 'NOTICE', 'G2B', 'NOTICE', '{}'::jsonb, ?, 'QUEUED', 0, 3, now(), false,
				        '{"schema_version":2}'::jsonb, ?::jsonb)
				""", IdGenerator.newId(), key, CRITERIA), "ck_sync_jobs_checkpoint");
	}

	// 045

	@Test
	void 확인된_외부_식별자는_한_기업에만_속한다() {
		String corpCode = uniqueKey();
		insertIdentifier(insertCompany(), corpCode, "VERIFIED");
		insertIdentifier(insertCompany(), corpCode, "UNVERIFIED");

		assertRejected(() -> insertIdentifier(insertCompany(), corpCode, "VERIFIED"),
			"uqx_company_external_identifiers_verified");
	}

	// 044

	@Test
	void 출처_위치_JSON이_계약에_맞지_않으면_거절한다() {
		UUID company = insertCompany();
		UUID call = insertApiCall(null);

		insertVerification(company, call, sourceRef(call));
		assertRejected(() -> insertVerification(company, call, "{\"schema_version\":1}"),
			"ck_company_verifications_source_ref");
	}

	// 048

	@Test
	void 후보_승인과_거절은_검토자와_시각을_남긴다() {
		UUID candidate = insertCandidate(insertCompany(), insertApiCall(null));

		assertRejected(() -> jdbc.update(
			"UPDATE company_match_candidates SET review_status = 'APPROVED' WHERE id = ?", candidate),
			"ck_match_cand_reviewed");
		jdbc.update("""
				UPDATE company_match_candidates
				SET review_status = 'APPROVED', reviewed_by_ref = 'user:1', reviewed_at = now()
				WHERE id = ?
				""", candidate);
	}

	@Test
	void 사람이_확인한_후보는_회원_ID와_user_검토자를_함께_남긴다() {
		UUID candidate = insertCandidate(insertCompany(), insertApiCall(null));
		UUID user = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
				                   account_status, email_verified_at)
				VALUES (?, ?, 'sai42.kr', '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
				""", user, "user-" + user + "@sai42.kr");

		// 자동 승인(system:...)에는 회원 ID를 두지 않는다
		assertRejected(() -> jdbc.update("""
				UPDATE company_match_candidates
				SET review_status = 'APPROVED', reviewed_by_ref = 'system:nps-match-v1', reviewed_at = now(),
				    reviewed_by_user_id = ?
				WHERE id = ?
				""", user, candidate), "ck_match_cand_reviewed_by_user");
		jdbc.update("""
				UPDATE company_match_candidates
				SET review_status = 'REJECTED', reviewed_by_ref = 'user', reviewed_at = now(), reviewed_by_user_id = ?
				WHERE id = ?
				""", user, candidate);
	}

	// 049

	@Test
	void 범위_키는_scope_json의_키_순서와_무관하게_같다() {
		UUID company = insertCompany();
		UUID call = insertApiCall(null);

		UUID first = insertObservation(company, call, "/0", "{\"year\":2025,\"basis\":\"ANNUAL\"}", "PRESENT", "\"10\"");
		UUID second = insertObservation(company, call, "/1", "{\"basis\":\"ANNUAL\",  \"year\":2025}", "PRESENT", "\"10\"");

		String firstKey = scopeKey(first);
		assertThat(firstKey).isEqualTo(scopeKey(second)).hasSize(64);
		assertThat(jdbc.queryForObject("SELECT fn_scope_key('{\"year\":2024}'::jsonb)", String.class))
			.isNotEqualTo(firstKey);
	}

	@Test
	void 같은_호출_위치_필드_범위의_관측은_한_번만_저장한다() {
		UUID company = insertCompany();
		UUID call = insertApiCall(null);
		insertObservation(company, call, "/0", "{\"year\":2025}", "PRESENT", "\"10\"");

		assertRejected(() -> insertObservation(company, call, "/0", "{ \"year\" : 2025 }", "PRESENT", "\"11\""),
			"uq_source_observations");
		insertObservation(company, call, "/0", "{\"year\":2024}", "PRESENT", "\"9\"");
	}

	@Test
	void 관측은_기업이나_후보에_귀속되고_값이_있다고_하면_값이_있어야_한다() {
		UUID company = insertCompany();
		UUID call = insertApiCall(null);

		assertRejected(() -> insertObservation(null, call, "/0", "{}", "PRESENT", "\"10\""), "ck_source_obs_owner");
		assertRejected(() -> insertObservation(company, call, "/0", "{}", "PRESENT", null),
			"ck_source_obs_present_has_value");
		assertRejected(() -> insertObservation(company, call, "/0", "{}", "PRESENT", "null"),
			"ck_source_obs_value_json");
		insertObservation(company, call, "/0", "{}", "NOT_PROVIDED", null);
	}

	private Boolean envelope(String json) {
		return jdbc.queryForObject("SELECT fn_check_collection_checkpoint_json(?::jsonb)", Boolean.class, json);
	}

	private String scopeKey(UUID observation) {
		return jdbc.queryForObject("SELECT scope_key FROM source_observations WHERE id = ?", String.class, observation);
	}

	private UUID insertCompany() {
		UUID id = IdGenerator.newId();
		String brn = String.format("%010d", Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 10_000_000_000L));
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')",
			id, brn);
		return id;
	}

	private UUID insertApiCall(UUID syncJobId) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO api_call (id, external_api_sync_job_id, source_system, service_name, operation_name,
				                      schema_version, adapter_version, mapping_version, policy_version,
				                      request_params_json, request_scope_json, requested_at, call_status,
				                      response_availability, response_metadata_json)
				VALUES (?, ?, 'DART', 'company', 'company.json', 'v1', 'v1', 'v1', 'v1',
				        '{}'::jsonb, '{}'::jsonb, now(), 'IN_PROGRESS', 'NOT_STORED', '{}'::jsonb)
				""", id, syncJobId);
		return id;
	}

	private UUID insertConnection(UUID company) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_source_connections (id, company_id, source_system, domain_code, connection_status,
				                                        collection_scope_json)
				VALUES (?, ?, 'DART', 'COMPANY_OUTLINE', 'ACTIVE', '{}'::jsonb)
				""", id, company);
		return id;
	}

	private UUID insertNoticeJob(String key) {
		return insertJob("NOTICE", null, key);
	}

	private UUID insertJob(String jobType, UUID connection, String key) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO external_api_sync_jobs (id, company_source_connection_id, job_type, source_system, domain_code,
				                                    scope_json, idempotency_key, job_status, attempt_count, max_attempts,
				                                    requested_at, collection_complete, checkpoint_json,
				                                    completion_criteria_json)
				VALUES (?, ?, ?, 'G2B', 'NOTICE', '{}'::jsonb, ?, 'QUEUED', 0, 3, now(), false, ?::jsonb, ?::jsonb)
				""", id, connection, jobType, key, CHECKPOINT, CRITERIA);
		return id;
	}

	private void insertIdentifier(UUID company, String value, String status) {
		jdbc.update("""
				INSERT INTO company_external_identifiers (id, company_id, source_system, identifier_type, identifier_value,
				                                          verification_status, source_refs_json)
				VALUES (?, ?, 'DART', 'DART_CORP_CODE', ?, ?, '[]'::jsonb)
				""", IdGenerator.newId(), company, value, status);
	}

	private void insertVerification(UUID company, UUID call, String sourceRef) {
		jdbc.update("""
				INSERT INTO company_verifications (id, company_id, verification_type, verification_status, checked_at,
				                                   api_call_id, record_locator, source_ref_json)
				VALUES (?, ?, 'BUSINESS_STATUS', 'VERIFIED', now(), ?, ?, ?::jsonb)
				""", IdGenerator.newId(), company, call, "/data/" + UUID.randomUUID(), sourceRef);
	}

	private UUID insertCandidate(UUID company, UUID call) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_match_candidates (id, api_call_id, company_id, source_system, candidate_type,
				                                      candidate_business_key, candidate_name, candidate_identifiers_json,
				                                      match_basis_json, review_status, record_locator, source_ref_json)
				VALUES (?, ?, ?, 'DART', 'DART_CORPORATION', '00126380', '사이42', '{}'::jsonb, '{}'::jsonb,
				        'UNREVIEWED', '/list/0', ?::jsonb)
				""", id, call, company, sourceRef(call));
		return id;
	}

	private UUID insertObservation(UUID company, UUID call, String locator, String scope, String valueStatus,
		String valueJson) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO source_observations (id, company_id, api_call_id, field_code, value_json, observed_at,
				                                 scope_json, normalization_version, verification_status, value_status,
				                                 observation_hash, record_locator, source_ref_json, source_field_path)
				VALUES (?, ?, ?, 'EMPLOYEE_COUNT', ?::jsonb, now(), ?::jsonb, 'v1', 'UNVERIFIED', ?, 'hash', ?, ?::jsonb,
				        '/emp_cnt')
				""", id, company, call, valueJson, scope, valueStatus, locator, sourceRef(call));
		return id;
	}

	private static String sourceRef(UUID call) {
		return "{\"schema_version\":1,\"api_call_id\":\"" + call
			+ "\",\"record_locator\":\"/list/0\",\"source_field_path\":\"/corp_code\"}";
	}

	private static String uniqueKey() {
		return UUID.randomUUID().toString();
	}

	private static void assertRejected(Runnable statement, String constraintName) {
		assertThatThrownBy(statement::run)
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining(constraintName);
	}
}
