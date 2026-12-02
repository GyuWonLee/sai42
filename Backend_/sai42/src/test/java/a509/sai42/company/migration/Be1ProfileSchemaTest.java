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
 * 기업 프로필 테이블(050~056)의 DB 제약을 확인한다.
 * 확정 후 불변·최종화·같은 기업 검사는 서비스 규칙이고(docs/backend/service-rules.md), 여기서는 DB 제약만 본다.
 */
@IntegrationTest
class Be1ProfileSchemaTest {

	private static final String FEATURES = "{\"schema_version\":1,\"collection_state\":\"COMPLETE\",\"items\":[]}";

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 프로필_테이블이_모두_생성된다() {
		List<String> tables = jdbc.queryForList("""
				SELECT table_name FROM information_schema.tables
				WHERE table_schema = current_schema() AND table_name IN
				      ('user_supplements', 'resolved_profile_values', 'resolved_profile_value_sources',
				       'company_profile_revisions', 'company_profile_revision_values', 'company_evidence',
				       'company_profile_revision_evidence')
				""", String.class);

		assertThat(tables).hasSize(7);
	}

	// 050

	@Test
	void 문서_검수_보완값만_검수_결과를_가리킨다() {
		UUID company = insertCompany();
		UUID user = insertUser();

		assertRejected(() -> insertSupplement(company, user, UUID.randomUUID(), 1, "DOCUMENT_REVIEW", null),
			"ck_user_supplements_document_review");
		assertRejected(() -> insertSupplement(company, user, UUID.randomUUID(), 1, "DIRECT_INPUT", UUID.randomUUID()),
			"ck_user_supplements_document_review");
	}

	@Test
	void 문서_검수_보완값은_실제_검수_결과만_가리킨다() {
		// 050 → 079 FK는 문서 테이블 마이그레이션(V202610281400_01)에서 등록했다.
		assertRejected(() -> insertSupplement(insertCompany(), insertUser(), UUID.randomUUID(), 1, "DOCUMENT_REVIEW",
			UUID.randomUUID()), "fk_user_supplements_value_review");
	}

	@Test
	void 같은_항목의_같은_버전은_하나뿐이고_자기_자신을_대체할_수_없다() {
		UUID company = insertCompany();
		UUID user = insertUser();
		UUID item = UUID.randomUUID();
		UUID first = insertSupplement(company, user, item, 1, "DIRECT_INPUT", null);

		assertRejected(() -> insertSupplement(company, user, item, 1, "DIRECT_INPUT", null),
			"uq_user_supplements_item_version");
		insertSupplement(company, user, item, 2, "DIRECT_INPUT", null);
		assertRejected(() -> jdbc.update("UPDATE user_supplements SET supersedes_ref = id WHERE id = ?", first),
			"ck_user_supplements_not_self_superseding");
	}

	@Test
	void 충돌_확인한_공공_값은_실제_관측만_가리킨다() {
		UUID company = insertCompany();
		UUID supplement = insertSupplement(company, insertUser(), UUID.randomUUID(), 1, "DIRECT_INPUT", null);

		assertRejected(() -> jdbc.update("""
				UPDATE user_supplements SET conflict_acknowledged_observation_id = ? WHERE id = ?
				""", UUID.randomUUID(), supplement), "fk_user_supplements_conflict_ack");
		jdbc.update("UPDATE user_supplements SET conflict_acknowledged_observation_id = ? WHERE id = ?",
			insertObservation(company), supplement);
	}

	// 051

	@Test
	void 충돌_대표값만_정해진_충돌_사유_코드를_갖는다() {
		UUID value = insertResolvedValue(insertCompany());

		assertRejected(() -> jdbc.update("UPDATE resolved_profile_values SET resolution_status = 'CONFLICT' WHERE id = ?",
			value), "ck_resolved_values_conflict_has_code");
		assertRejected(() -> jdbc.update("UPDATE resolved_profile_values SET conflict_code = 'PUBLIC_REQUIRED' WHERE id = ?",
			value), "ck_resolved_values_conflict_has_code");
		assertRejected(() -> jdbc.update("""
				UPDATE resolved_profile_values SET resolution_status = 'CONFLICT', conflict_code = 'OTHER' WHERE id = ?
				""", value), "ck_resolved_values_conflict_code");
		jdbc.update("""
				UPDATE resolved_profile_values SET resolution_status = 'CONFLICT', conflict_code = 'PUBLIC_REQUIRED'
				WHERE id = ?
				""", value);
	}

	// 052

	@Test
	void 대표값_출처는_관측과_보완값_중_정확히_하나다() {
		UUID company = insertCompany();
		UUID value = insertResolvedValue(company);
		UUID observation = insertObservation(company);
		UUID supplement = insertSupplement(company, insertUser(), UUID.randomUUID(), 1, "DIRECT_INPUT", null);

		insertValueSource(value, observation, null);
		assertRejected(() -> insertValueSource(value, observation, supplement), "ck_value_sources_one_input");
		assertRejected(() -> insertValueSource(value, null, null), "ck_value_sources_one_input");
		assertRejected(() -> insertValueSource(value, observation, null),
			"uqx_resolved_profile_value_sources_observation");
	}

	// 053

	@Test
	void 프로필_특징_JSON은_봉투와_필수_키를_갖춰야_한다() {
		UUID company = insertCompany();

		insertRevision(company, 1, FEATURES);
		assertRejected(() -> insertRevision(company, 2, "{\"schema_version\":1}"), "ck_profile_rev_features_keys");
		assertRejected(() -> insertRevision(company, 2, "{\"schema_version\":\"1\",\"collection_state\":\"X\"}"),
			"ck_profile_rev_features");
		assertRejected(() -> insertRevision(company, 1, FEATURES), "uq_company_profile_revisions_no");
	}

	@Test
	void 확정_프로필은_확정_시각이_있어야_한다() {
		UUID revision = insertRevision(insertCompany(), 1, FEATURES);

		assertRejected(() -> jdbc.update(
			"UPDATE company_profile_revisions SET profile_status = 'FINALIZED' WHERE id = ?", revision),
			"ck_profile_rev_finalized_at");
		jdbc.update("""
				UPDATE company_profile_revisions SET profile_status = 'FINALIZED', finalized_at = now() WHERE id = ?
				""", revision);
	}

	// 054

	@Test
	void 프로필_버전에는_필드와_범위마다_대표값_하나만_넣는다() {
		UUID company = insertCompany();
		UUID revision = insertRevision(company, 1, FEATURES);
		UUID value = insertResolvedValue(company);
		String scopeKey = jdbc.queryForObject("SELECT fn_scope_key('{}'::jsonb)", String.class);

		insertRevisionValue(revision, value, scopeKey);
		assertRejected(() -> insertRevisionValue(revision, insertResolvedValue(company), scopeKey),
			"pk_company_profile_revision_values");
	}

	// 055·056

	@Test
	void 보완값_근거는_같은_기업의_보완값만_가리킨다() {
		UUID company = insertCompany();
		UUID otherCompany = insertCompany();
		UUID supplement = insertSupplement(otherCompany, insertUser(), UUID.randomUUID(), 1, "DIRECT_INPUT", null);

		assertRejected(() -> insertEvidence(company, null, supplement), "fk_company_evidence_supplement");
		insertEvidence(otherCompany, null, supplement);
	}

	@Test
	void 근거는_관측과_보완값_중_정확히_하나에서_나온다() {
		UUID company = insertCompany();
		UUID observation = insertObservation(company);
		UUID supplement = insertSupplement(company, insertUser(), UUID.randomUUID(), 1, "DIRECT_INPUT", null);

		insertEvidence(company, observation, null);
		assertRejected(() -> insertEvidence(company, observation, supplement), "ck_company_evidence_one_source");
		assertRejected(() -> insertEvidence(company, null, null), "ck_company_evidence_one_source");
	}

	@Test
	void 같은_근거를_한_프로필_버전에_두_번_넣을_수_없다() {
		UUID company = insertCompany();
		UUID revision = insertRevision(company, 1, FEATURES);
		UUID evidence = insertEvidence(company, insertObservation(company), null);

		insertRevisionEvidence(revision, evidence);
		assertRejected(() -> insertRevisionEvidence(revision, evidence), "uq_profile_rev_evidence");
	}

	private UUID insertCompany() {
		UUID id = IdGenerator.newId();
		String brn = String.format("%010d", Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 10_000_000_000L));
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')",
			id, brn);
		return id;
	}

	private UUID insertUser() {
		UUID id = IdGenerator.newId();
		String email = "user-" + UUID.randomUUID() + "@sai42.kr";
		jdbc.update("""
				INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
				                   account_status, email_verified_at)
				VALUES (?, ?, 'sai42.kr', '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
				""", id, email);
		return id;
	}

	private UUID insertObservation(UUID company) {
		UUID call = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
				                      mapping_version, policy_version, request_params_json, request_scope_json,
				                      requested_at, call_status, response_availability, response_metadata_json)
				VALUES (?, 'DART', 'company', 'company.json', 'v1', 'v1', 'v1', 'v1', '{}'::jsonb, '{}'::jsonb, now(),
				        'IN_PROGRESS', 'NOT_STORED', '{}'::jsonb)
				""", call);
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO source_observations (id, company_id, api_call_id, field_code, value_json, observed_at,
				                                 scope_json, normalization_version, verification_status, value_status,
				                                 observation_hash, record_locator, source_ref_json, source_field_path)
				VALUES (?, ?, ?, 'EMPLOYEE_COUNT', '10'::jsonb, now(), '{}'::jsonb, 'v1', 'UNVERIFIED', 'PRESENT', 'hash',
				        '/list/0', ?::jsonb, '/emp_cnt')
				""", id, company, call, "{\"schema_version\":1,\"api_call_id\":\"" + call
			+ "\",\"record_locator\":\"/list/0\",\"source_field_path\":\"/emp_cnt\"}");
		return id;
	}

	private UUID insertSupplement(UUID company, UUID user, UUID item, int version, String type, UUID review) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
				                              supplement_type, verification_status, submitted_at,
				                              company_document_value_review_id, item_id, item_version, item_status)
				VALUES (?, ?, ?, 'EMPLOYEE_COUNT', '12'::jsonb, '{}'::jsonb, ?, 'UNVERIFIED', now(), ?, ?, ?, 'ACTIVE')
				""", id, company, user, type, review, item, version);
		return id;
	}

	private UUID insertResolvedValue(UUID company) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO resolved_profile_values (id, company_id, field_code, value_json, scope_json, resolution_method,
				                                     resolution_policy_version, normalization_version,
				                                     resolution_reason, resolution_status, value_hash, data_basis)
				VALUES (?, ?, 'EMPLOYEE_COUNT', '10'::jsonb, '{}'::jsonb, 'SINGLE_SOURCE', 'v1', 'v1', '단일 출처',
				        'RESOLVED', 'hash', 'PUBLIC_ONLY')
				""", id, company);
		return id;
	}

	private void insertValueSource(UUID value, UUID observation, UUID supplement) {
		jdbc.update("""
				INSERT INTO resolved_profile_value_sources (id, resolved_profile_value_id, source_observation_id,
				                                            user_supplement_id, input_role, source_order)
				VALUES (?, ?, ?, ?, 'PRIMARY', 0)
				""", IdGenerator.newId(), value, observation, supplement);
	}

	private UUID insertRevision(UUID company, int revisionNo, String features) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_profile_revisions (id, company_id, revision_no, schema_version, profile_status,
				                                       profile_hash, features_json, frozen_inputs_json,
				                                       generation_policy_version, basis_at, change_reason, data_basis)
				VALUES (?, ?, ?, '1', 'DRAFT', 'hash', ?::jsonb, '{}'::jsonb, 'v1', now(), '가입 후 자동 구축',
				        'PUBLIC_ONLY')
				""", id, company, revisionNo, features);
		return id;
	}

	private void insertRevisionValue(UUID revision, UUID value, String scopeKey) {
		jdbc.update("""
				INSERT INTO company_profile_revision_values (company_profile_revision_id, resolved_profile_value_id,
				                                             field_code, scope_key, display_order)
				VALUES (?, ?, 'EMPLOYEE_COUNT', ?, 0)
				""", revision, value, scopeKey);
	}

	private UUID insertEvidence(UUID company, UUID observation, UUID supplement) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_evidence (id, company_id, source_observation_id, user_supplement_id, evidence_type,
				                              title, structured_value_json, verification_status, content_hash,
				                              availability_status)
				VALUES (?, ?, ?, ?, 'WORKFORCE', '상시 근로자 수', '{}'::jsonb, 'UNVERIFIED', 'hash', 'AVAILABLE')
				""", id, company, observation, supplement);
		return id;
	}

	private void insertRevisionEvidence(UUID revision, UUID evidence) {
		jdbc.update("""
				INSERT INTO company_profile_revision_evidence (id, company_profile_revision_id, company_evidence_id,
				                                               evidence_role, included_reason, evidence_hash)
				VALUES (?, ?, ?, 'ELIGIBILITY', '자격 판단', 'hash')
				""", IdGenerator.newId(), revision, evidence);
	}

	private static void assertRejected(Runnable statement, String constraintName) {
		assertThatThrownBy(statement::run)
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining(constraintName);
	}
}
