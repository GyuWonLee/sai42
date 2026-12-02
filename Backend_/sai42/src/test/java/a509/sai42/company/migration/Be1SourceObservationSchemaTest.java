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
 * 기업 원천 관측 테이블(060~065·081~088·096~098)의 DB 제약을 확인한다.
 * 추가 전용·같은 기업 검사는 서비스 규칙이고(docs/backend/service-rules.md), 여기서는 틀리기 쉬운 DB 제약만 본다.
 */
@IntegrationTest
class Be1SourceObservationSchemaTest {

	private static final String RAW_SUCCEEDED = "{\"schema_version\":1,\"parse_status\":\"SUCCEEDED\",\"values\":{\"sm\":\"12\"}}";

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void 원천_관측_테이블이_모두_생성된다() {
		List<String> tables = jdbc.queryForList("""
				SELECT table_name FROM information_schema.tables
				WHERE table_schema = current_schema() AND table_name IN
				      ('company_workplaces', 'company_employment_snapshots', 'company_financial_statements',
				       'company_financial_accounts', 'company_disclosures', 'company_procurement_registrations',
				       'company_sanction_checks', 'company_sanction_records', 'company_addresses', 'company_listings',
				       'dart_employee_statuses', 'dart_audits', 'company_industry_registrations',
				       'company_supply_products', 'company_workforce_indicators', 'company_audit_observations',
				       'company_business_status_details')
				""", String.class);

		assertThat(tables).hasSize(17);
	}

	// 098 → 044

	@Test
	void 사업자_상태_상세는_같은_기업의_확인_결과_하나에만_붙는다() {
		UUID company = insertCompany();
		UUID call = insertApiCall();
		UUID verification = insertVerification(company, call);

		insertStatusDetail(company, verification, call);
		assertRejected(() -> insertStatusDetail(company, verification, call),
			"uq_business_status_details_verification");
		assertRejected(() -> insertStatusDetail(insertCompany(), insertVerification(company, call), call),
			"fk_business_status_verification");
	}

	// 061

	@Test
	void 고용_스냅샷_기준월은_1일로_저장한다() {
		UUID call = insertApiCall();

		insertSnapshot(call, "2026-09-01");
		assertRejected(() -> insertSnapshot(call, "2026-09-15"), "ck_employment_basis_month");
	}

	// 063·085 raw_values_json

	@Test
	void 원천_값_JSON은_공통_계약을_따르고_인증키를_담을_수_없다() {
		UUID company = insertCompany();
		UUID call = insertApiCall();
		UUID statement = insertStatement(company, call);

		insertAccount(statement, call, 0, RAW_SUCCEEDED);
		insertAccount(statement, call, 1, null);
		assertRejected(() -> insertAccount(statement, call, 2,
			"{\"schema_version\":1,\"parse_status\":\"SUCCEEDED\",\"values\":{\"crtfc_key\":\"x\"}}"),
			"ck_fin_accounts_raw_values");

		insertEmployeeStatus(company, call, 0, RAW_SUCCEEDED);
		assertRejected(() -> insertEmployeeStatus(company, call, 1, "{\"schema_version\":1}"),
			"ck_dart_emp_raw_values");
	}

	// 083·065 주소 줄(V202610281600_01 보완)

	@Test
	void 주소_첫_줄은_비어_있을_수_없고_조달업체_주소는_선택이다() {
		UUID company = insertCompany();
		UUID call = insertApiCall();

		insertAddress(company, call, "/items/0", "서울특별시 강남구 테헤란로 212");
		assertRejected(() -> insertAddress(company, call, "/items/1", "  "), "ck_addresses_address_line1");
		assertRejected(() -> insertAddress(company, call, "/items/2", null), "address_line1");

		jdbc.update("""
				INSERT INTO company_procurement_registrations (id, company_id, basis_at, api_call_id, record_locator,
				                                               source_ref_json)
				VALUES (?, ?, now(), ?, '/items/0', ?::jsonb)
				""", IdGenerator.newId(), company, call, sourceRef(call));
	}

	// 082

	@Test
	void 값이_미정인_제재_종류는_text라_원천_값을_그대로_받는다() {
		// 프로필 자동 구축(원천 매핑) 때 DOMAIN을 적용하면 이 테스트를 DOMAIN 거절로 바꾼다.
		UUID check = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_sanction_checks (id, company_id, api_call_id, query_scope_json, checked_at,
				                                     check_status)
				VALUES (?, ?, ?, '{}'::jsonb, now(), 'FOUND')
				""", check, insertCompany(), insertApiCall());

		jdbc.update("""
				INSERT INTO company_sanction_records (id, company_sanction_check_id, source_event_key, sanction_type)
				VALUES (?, ?, 'event-1', '부정당업자 제재')
				""", IdGenerator.newId(), check);
		assertThat(jdbc.queryForObject(
			"SELECT verification_status FROM company_sanction_records WHERE company_sanction_check_id = ?",
			String.class, check)).isEqualTo("UNKNOWN");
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
				VALUES (?, 'DART', 'company', 'company.json', 'v1', 'v1', 'v1', 'v1', '{}'::jsonb, '{}'::jsonb, now(),
				        'IN_PROGRESS', 'NOT_STORED', '{}'::jsonb)
				""", id);
		return id;
	}

	private UUID insertVerification(UUID company, UUID call) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_verifications (id, company_id, verification_type, verification_status, checked_at,
				                                   api_call_id, record_locator, source_ref_json)
				VALUES (?, ?, 'BUSINESS_STATUS', 'VERIFIED', now(), ?, ?, ?::jsonb)
				""", id, company, call, "/data/" + id, sourceRef(call));
		return id;
	}

	private void insertStatusDetail(UUID company, UUID verification, UUID call) {
		jdbc.update("""
				INSERT INTO company_business_status_details (id, company_id, company_verification_id, checked_at,
				                                             api_call_id, record_locator, source_ref_json)
				VALUES (?, ?, ?, now(), ?, '/data/0', ?::jsonb)
				""", IdGenerator.newId(), company, verification, call, sourceRef(call));
	}

	private void insertAddress(UUID company, UUID call, String locator, String addressLine1) {
		jdbc.update("""
				INSERT INTO company_addresses (id, company_id, address_type, address_line1, source_type,
				                               verification_status, api_call_id, record_locator, source_ref_json)
				VALUES (?, ?, 'HEAD_OFFICE', ?, 'G2B', 'UNVERIFIED', ?, ?, ?::jsonb)
				""", IdGenerator.newId(), company, addressLine1, call, locator, sourceRef(call));
	}

	private void insertSnapshot(UUID call, String basisMonth) {
		jdbc.update("""
				INSERT INTO company_employment_snapshots (id, api_call_id, source_workplace_key, source_sequence,
				                                          basis_month, verification_status, record_locator,
				                                          source_ref_json)
				VALUES (?, ?, 'wp-1', ?, ?::date, 'UNVERIFIED', '/items/0', ?::jsonb)
				""", IdGenerator.newId(), call, UUID.randomUUID().toString(), basisMonth, sourceRef(call));
	}

	private UUID insertStatement(UUID company, UUID call) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_financial_statements (id, company_id, source_system, business_year, report_code,
				                                          statement_division_code, consolidation_type, observed_at,
				                                          report_version, api_call_id, record_locator, source_ref_json)
				VALUES (?, ?, 'DART', 2025, '11011', 'BS', 'OFS', now(), 'v1', ?, '/list/0', ?::jsonb)
				""", id, company, call, sourceRef(call));
		return id;
	}

	private void insertAccount(UUID statement, UUID call, int order, String rawValues) {
		jdbc.update("""
				INSERT INTO company_financial_accounts (id, company_financial_statement_id, account_name, source_order,
				                                        value_status, api_call_id, record_locator, source_ref_json,
				                                        raw_values_json)
				VALUES (?, ?, '매출액', ?, 'PRESENT', ?, '/list/0', ?::jsonb, ?::jsonb)
				""", IdGenerator.newId(), statement, order, call, sourceRef(call), rawValues);
	}

	private void insertEmployeeStatus(UUID company, UUID call, int order, String rawValues) {
		jdbc.update("""
				INSERT INTO dart_employee_statuses (id, company_id, business_year, report_code, source_order,
				                                    raw_values_json, api_call_id, record_locator, source_ref_json)
				VALUES (?, ?, 2025, '11011', ?, ?::jsonb, ?, '/list/0', ?::jsonb)
				""", IdGenerator.newId(), company, order, rawValues, call, sourceRef(call));
	}

	private static String sourceRef(UUID call) {
		return "{\"schema_version\":1,\"api_call_id\":\"" + call
			+ "\",\"record_locator\":\"/list/0\",\"source_field_path\":\"/value\"}";
	}

	private static void assertRejected(Runnable statement, String constraintName) {
		assertThatThrownBy(statement::run)
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining(constraintName);
	}
}
