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
 * 계약·R&D·특허·실적 테이블(066~074·089~095·099·100)의 DB 제약을 확인한다.
 * 같은 기업 검사·070 검증 후 불변은 서비스 규칙이고(docs/backend/service-rules.md), 여기서는 틀리기 쉬운 DB 제약만 본다.
 */
@IntegrationTest
class Be1ContractRndPatentSchemaTest {

	private static final String FUNDS = "{\"schema_version\":1,\"collection_state\":\"COMPLETE\",\"items\":[]}";

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 계약_연구개발_특허_실적_테이블이_모두_생성된다() {
		List<String> tables = jdbc.queryForList("""
				SELECT table_name FROM information_schema.tables
				WHERE table_schema = current_schema() AND table_name IN
				      ('procurement_contracts', 'procurement_contract_changes', 'procurement_contract_source_links',
				       'company_contract_relations', 'company_rnd_projects', 'patents', 'patent_parties',
				       'patent_classifications', 'company_patent_relations', 'company_projects',
				       'company_project_sources', 'procurement_awards', 'company_project_evidence',
				       'ntis_project_records', 'ntis_project_classifications', 'ntis_project_relations',
				       'patent_publications', 'patent_media')
				""", String.class);

		assertThat(tables).hasSize(18);
	}

	// 074 → 072

	@Test
	void 기업_특허_관계의_당사자는_같은_특허의_당사자만_가리킨다() {
		UUID company = insertCompany();
		UUID call = insertApiCall();
		UUID patent = insertPatent();
		UUID otherPatent = insertPatent();
		UUID party = insertPatentParty(patent, call);

		insertPatentRelation(company, patent, party, "APPLICANT");
		assertRejected(() -> insertPatentRelation(company, otherPatent, party, "APPLICANT"), "fk_patent_rel_party");
		insertPatentRelation(company, otherPatent, null, "RIGHT_HOLDER");
	}

	@Test
	void 특허_후보를_확인한_회원은_확인_시각과_함께_남긴다() {
		UUID company = insertCompany();
		UUID patent = insertPatent();
		insertPatentRelation(company, patent, null, "APPLICANT");
		UUID relation = jdbc.queryForObject("SELECT id FROM company_patent_relations WHERE company_id = ?",
			UUID.class, company);
		UUID user = insertUser();

		assertRejected(() -> jdbc.update("""
				UPDATE company_patent_relations SET verification_status = 'VERIFIED', match_method = 'MANUAL',
				    confirmed_by_user_id = ? WHERE id = ?
				""", user, relation), "ck_patent_rel_confirmed_at");
		assertRejected(() -> jdbc.update("""
				UPDATE company_patent_relations SET confirmed_by_user_id = ?, confirmed_at = now() WHERE id = ?
				""", UUID.randomUUID(), relation), "fk_patent_rel_confirmed_by");
		jdbc.update("""
				UPDATE company_patent_relations SET verification_status = 'VERIFIED', match_method = 'MANUAL',
				    confirmed_by_user_id = ?, confirmed_at = now() WHERE id = ?
				""", user, relation);
	}

	// 090

	@Test
	void 실적_출처는_네_원천_중_정확히_하나이고_원천별로_한_번만_연결한다() {
		UUID company = insertCompany();
		UUID project = insertProject(company, null);
		UUID rnd = insertRndProject(company, insertNtisRecord(insertApiCall(), "UNKNOWN"), "UNKNOWN", null);
		UUID supplement = insertSupplement(company);

		insertProjectSource(project, rnd, null);
		assertRejected(() -> insertProjectSource(project, rnd, null), "uqx_company_project_sources_rnd");
		assertRejected(() -> insertProjectSource(project, rnd, supplement), "ck_project_sources_one_source");
		assertRejected(() -> insertProjectSource(project, null, null), "ck_project_sources_one_source");
		insertProjectSource(project, null, supplement);
	}

	// 070

	@Test
	void 확인된_연구개발_이력은_과제번호_연도_참여_역할_매칭_근거가_필요하다() {
		UUID company = insertCompany();
		UUID record = insertNtisRecord(insertApiCall(), "UNKNOWN");

		assertRejected(() -> insertRndProject(company, record, "VERIFIED", null), "ck_rnd_verified_fields");
		UUID rnd = insertRndProject(company, record, "VERIFIED", "주관");
		assertRejected(() -> jdbc.update(
			"UPDATE company_rnd_projects SET previous_year_project_id = id WHERE id = ?", rnd),
			"ck_rnd_not_own_previous");
	}

	@Test
	void 연구비_내역과_키워드_JSON은_봉투와_필수_키를_갖춰야_한다() {
		UUID call = insertApiCall();
		UUID record = insertNtisRecord(call, "UNKNOWN");

		jdbc.update("UPDATE ntis_project_records SET funds_breakdown_json = ?::jsonb, keywords_json = ?::jsonb WHERE id = ?",
			FUNDS, FUNDS, record);
		assertRejected(() -> jdbc.update(
			"UPDATE ntis_project_records SET funds_breakdown_json = '{\"schema_version\":1}'::jsonb WHERE id = ?",
			record), "ck_ntis_records_funds_keys");
		assertRejected(() -> jdbc.update("""
				UPDATE ntis_project_records
				SET keywords_json = '{"schema_version":2,"collection_state":"COMPLETE"}'::jsonb
				WHERE id = ?
				""", record), "ck_ntis_records_keywords");
	}

	// 093·070 임시 text

	@Test
	void 값이_미정인_사전_컬럼은_text지만_NOT_NULL과_DEFAULT는_ERD대로_유지한다() {
		// 원천 매핑이 확정돼 DOMAIN으로 바꾸면 이 테스트를 DOMAIN 거절로 바꾼다.
		UUID record = insertNtisRecord(insertApiCall(), null);

		assertThat(jdbc.queryForObject("SELECT publicity_status FROM ntis_project_records WHERE id = ?", String.class,
			record)).isEqualTo("UNKNOWN");
		assertRejected(() -> jdbc.update("UPDATE ntis_project_records SET publicity_status = NULL WHERE id = ?", record),
			"publicity_status");
		jdbc.update("UPDATE ntis_project_records SET publicity_status = '공개' WHERE id = ?", record);
	}

	// 069

	@Test
	void 지분율이_있는_확인된_계약_관계는_귀속_금액이_있어야_한다() {
		UUID company = insertCompany();
		UUID call = insertApiCall();
		UUID link = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO procurement_contract_source_links (id, api_call_id, number_type, source_contract_no,
				                                               source_snapshot_json, match_status, match_basis_json,
				                                               observed_at, record_locator, source_ref_json)
				VALUES (?, ?, 'SOURCE_CONTRACT_NO', 'C-1', '{}'::jsonb, 'MATCHED', '{}'::jsonb, now(), '/items/0', ?::jsonb)
				""", link, call, sourceRef(call));

		assertRejected(() -> insertContractRelation(company, link, "VERIFIED", null), "ck_contract_rel_verified_share_amount");
		insertContractRelation(company, link, "UNVERIFIED", null);
		insertContractRelation(company, link, "VERIFIED", "1000000");
	}

	// 089 → 023(`notice`)

	@Test
	void 실적의_발주기관은_있는_기관만_가리키고_참조_중인_기관은_지울_수_없다() {
		UUID company = insertCompany();
		UUID organization = insertPublicOrganization();

		assertRejected(() -> insertProject(company, UUID.randomUUID()), "fk_company_projects_public_organization");
		insertProject(company, null);
		insertProject(company, organization);
		assertRejected(() -> jdbc.update("DELETE FROM public_organization WHERE id = ?", organization),
			"fk_company_projects_public_organization");
	}

	private UUID insertPublicOrganization() {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO public_organization (id, source_system, organization_code, organization_name, source_refs_json)
				VALUES (?, 'G2B', ?, 'OO공사', '[]'::jsonb)
				""", id, id.toString());
		return id;
	}

	private UUID insertCompany() {
		UUID id = IdGenerator.newId();
		String brn = String.format("%010d", Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 10_000_000_000L));
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')",
			id, brn);
		return id;
	}

	private UUID insertApiCall() {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
				                      mapping_version, policy_version, request_params_json, request_scope_json,
				                      requested_at, call_status, response_availability, response_metadata_json)
				VALUES (?, 'NTIS', 'project', 'search', 'v1', 'v1', 'v1', 'v1', '{}'::jsonb, '{}'::jsonb, now(),
				        'IN_PROGRESS', 'NOT_STORED', '{}'::jsonb)
				""", id);
		return id;
	}

	private UUID insertUser() {
		UUID user = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
				                   account_status, email_verified_at)
				VALUES (?, ?, 'sai42.kr', '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
				""", user, "user-" + user + "@sai42.kr");
		return user;
	}

	private UUID insertSupplement(UUID company) {
		UUID user = insertUser();
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
				                              supplement_type, verification_status, submitted_at, item_id, item_version,
				                              item_status)
				VALUES (?, ?, ?, 'PROJECT', '{}'::jsonb, '{}'::jsonb, 'DIRECT_INPUT', 'UNVERIFIED', now(), ?, 1, 'ACTIVE')
				""", id, company, user, UUID.randomUUID());
		return id;
	}

	private UUID insertPatent() {
		UUID id = IdGenerator.newId();
		jdbc.update("INSERT INTO patents (id, jurisdiction_code, application_number) VALUES (?, 'KR', ?)", id,
			UUID.randomUUID().toString());
		return id;
	}

	private UUID insertPatentParty(UUID patent, UUID call) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO patent_parties (id, patent_id, api_call_id, party_kind, party_order, record_locator)
				VALUES (?, ?, ?, 'APPLICANT', 0, '/items/0')
				""", id, patent, call);
		return id;
	}

	private void insertPatentRelation(UUID company, UUID patent, UUID party, String relationType) {
		jdbc.update("""
				INSERT INTO company_patent_relations (id, company_id, patent_id, patent_party_id, relation_type)
				VALUES (?, ?, ?, ?, ?)
				""", IdGenerator.newId(), company, patent, party, relationType);
	}

	private UUID insertNtisRecord(UUID call, String publicityStatus) {
		UUID id = IdGenerator.newId();
		if (publicityStatus == null) {
			jdbc.update("""
					INSERT INTO ntis_project_records (id, api_call_id, project_number, project_year, observation_version,
					                                  observed_at, record_locator, source_field_path)
					VALUES (?, ?, '1711000001', 2025, 1, now(), ?, '/item')
					""", id, call, "/items/" + id);
			return id;
		}
		jdbc.update("""
				INSERT INTO ntis_project_records (id, api_call_id, project_number, project_year, observation_version,
				                                  observed_at, publicity_status, record_locator, source_field_path)
				VALUES (?, ?, '1711000001', 2025, 1, now(), ?, ?, '/item')
				""", id, call, publicityStatus, "/items/" + id);
		return id;
	}

	private UUID insertRndProject(UUID company, UUID record, String verificationStatus, String companyRole) {
		UUID id = IdGenerator.newId();
		boolean verified = "VERIFIED".equals(verificationStatus) && companyRole != null;
		jdbc.update("""
				INSERT INTO company_rnd_projects (id, company_id, ntis_project_record_id, project_number, project_year,
				                                  company_role, verification_status, match_basis_json,
				                                  observation_version)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, 1)
				""", id, company, record, verified ? "1711000001" : null, verified ? 2025 : null, companyRole,
			verificationStatus, verified ? "{}" : null);
		return id;
	}

	private UUID insertProject(UUID company, UUID publicOrganization) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_projects (id, company_id, public_organization_id, project_name, amount_scope,
				                              verification_status, completion_status, project_hash, project_kind)
				VALUES (?, ?, ?, 'AI 플랫폼 구축', 'UNKNOWN', 'UNVERIFIED', 'UNKNOWN', 'hash', 'RND')
				""", id, company, publicOrganization);
		return id;
	}

	private void insertProjectSource(UUID project, UUID rnd, UUID supplement) {
		jdbc.update("""
				INSERT INTO company_project_sources (id, company_project_id, company_rnd_project_id, user_supplement_id,
				                                     source_role, match_basis_json, source_snapshot_json)
				VALUES (?, ?, ?, ?, 'PRIMARY', '{}'::jsonb, '{}'::jsonb)
				""", IdGenerator.newId(), project, rnd, supplement);
	}

	private void insertContractRelation(UUID company, UUID link, String verificationStatus, String amount) {
		jdbc.update("""
				INSERT INTO company_contract_relations (id, company_id, procurement_contract_source_link_id, party_role,
				                                        source_party_key, share_rate, attributed_amount,
				                                        verification_status, match_basis_json)
				VALUES (?, ?, ?, 'JOINT_MEMBER', ?, 40, ?::numeric, ?, '{}'::jsonb)
				""", IdGenerator.newId(), company, link, UUID.randomUUID().toString(), amount, verificationStatus);
	}

	private static String sourceRef(UUID call) {
		return "{\"schema_version\":1,\"api_call_id\":\"" + call
			+ "\",\"record_locator\":\"/items/0\",\"source_field_path\":\"/cntrctNo\"}";
	}

	private static void assertRejected(Runnable statement, String constraintName) {
		assertThatThrownBy(statement::run)
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining(constraintName);
	}
}
