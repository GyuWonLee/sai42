package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 공통 JSON 함수를 CHECK로 쓰는 BE2 테이블(V202610281914_02·V202610281915_02)과 FK(V202610281916_02)를 검증한다.
 * 함수는 BE1 공통 SQL이 제공하며, 최신 정의(V202610281800_00 완화본)가 적용됐는지도 확인한다.
 */
@IntegrationTest
class Be2SourceObservationMigrationTest {

	private static final String VALID_RAW_VALUES = """
		{"schema_version": 1, "parse_status": "SUCCEEDED", "values": {"bfSpecRgstNo": "R26BD00000001"}}""";

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Test
	void 공통_JSON_함수는_BE2가_다시_만들지_않고_한_벌만_있다() {
		assertThat(jdbcTemplate.queryForObject("""
				SELECT count(*) FROM pg_proc
				WHERE proname IN ('fn_check_raw_values_json', 'fn_check_source_ref_json')
				""", Integer.class)).isEqualTo(2);
	}

	@Nested
	class 사전규격_018 {

		@Test
		void 원천_값이_계약대로면_저장되고_없어도_된다() {
			insertPreSpec("R-1", VALID_RAW_VALUES);
			insertPreSpec("R-2", null);
		}

		@ParameterizedTest
		@ValueSource(strings = {
			"{\"parse_status\": \"SUCCEEDED\", \"values\": {}}",
			"{\"schema_version\": 1, \"parse_status\": \"FAILED\", \"values\": {}}",
			"{\"schema_version\": 1, \"parse_status\": \"NOT_COLLECTED\", \"values\": {\"a\": 1}}",
			"{\"schema_version\": 1, \"parse_status\": \"SUCCEEDED\", \"values\": {\"serviceKey\": \"x\"}}",
			"[]"})
		void 원천_값_계약을_어기면_거절된다(String rawValues) {
			assertThatThrownBy(() -> insertPreSpec("R-" + UUID.randomUUID(), rawValues))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 같은_원천의_등록번호는_한_번만_저장된다() {
			String registrationNo = "R-" + UUID.randomUUID();
			insertPreSpec(registrationNo, null);

			assertThatThrownBy(() -> insertPreSpec(registrationNo, null))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 사전규격_첨부는_있는_사전규격만_참조한다() {
			UUID preSpecId = insertPreSpec("R-" + UUID.randomUUID(), null);

			insertAttachment(preSpecId);
			assertThatThrownBy(() -> insertAttachment(UUID.randomUUID()))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_pre_spec_attachment_pre_spec");
		}
	}

	@Nested
	class 면허_제한_029 {

		@Test
		void 있는_제한_그룹에만_저장되고_원천_값_계약을_검사한다() {
			UUID groupId = insertLicenseLimitGroup();

			insertLicenseLimit(groupId, "item-1", VALID_RAW_VALUES);
			assertThatThrownBy(() -> insertLicenseLimit(UUID.randomUUID(), "item-2", null))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_notice_license_limit_group");
			assertThatThrownBy(() -> insertLicenseLimit(groupId, "item-3", "{\"schema_version\": 2}"))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 같은_그룹의_항목_ID는_한_번만_쓴다() {
			UUID groupId = insertLicenseLimitGroup();
			insertLicenseLimit(groupId, "item-1", null);

			assertThatThrownBy(() -> insertLicenseLimit(groupId, "item-1", null))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 허용_업종은_있는_제한_항목만_참조한다() {
			UUID limitId = insertLicenseLimit(insertLicenseLimitGroup(), "item-1", null);

			insertAllowedIndustry(limitId);
			assertThatThrownBy(() -> insertAllowedIndustry(UUID.randomUUID()))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_notice_allowed_industry_license_limit");
		}
	}

	@Nested
	class 발주계획_하위_036_037_038 {

		@Test
		void 출처_위치가_계약대로면_저장되고_발주계획_FK가_걸려_있다() {
			UUID apiCallId = MigrationTestRows.insertApiCall(jdbcTemplate);
			UUID orderPlanId = MigrationTestRows.insertOrderPlan(jdbcTemplate);

			insertProduct(orderPlanId, apiCallId, sourceRef(apiCallId, "/response/body/items/0", "/prdctClsfcNo"));
			insertSpecItem(orderPlanId, apiCallId, sourceRef(apiCallId, "/response/body/items/0", "/specNm"));
			insertConstructionDetail(orderPlanId, apiCallId,
				sourceRef(apiCallId, "/response/body/items/0", "/cnstwkRgnNm"), VALID_RAW_VALUES);

			assertThat(jdbcTemplate.queryForList("""
					SELECT c.conname FROM pg_constraint c
					WHERE c.contype = 'f' AND c.conrelid IN ('order_plan_product'::regclass,
					      'order_plan_spec_item'::regclass, 'order_plan_construction_detail'::regclass)
					""", String.class)).containsExactlyInAnyOrder("fk_order_plan_product_api_call", "fk_order_plan_product_order_plan",
				"fk_order_plan_spec_item_order_plan", "fk_order_plan_construction_detail_order_plan",
				"fk_order_plan_spec_item_api_call", "fk_order_plan_construction_detail_api_call");
		}

		@Test
		void 최신_완화본을_따라_빈_경로_구간과_공백_원천명을_허용한다() {
			UUID apiCallId = MigrationTestRows.insertApiCall(jdbcTemplate);

			insertProduct(MigrationTestRows.insertOrderPlan(jdbcTemplate), apiCallId, """
				{"schema_version": 1, "api_call_id": "%s", "record_locator": "/response/body/items//0",
				 "source_field_path": "/", "source_system": " "}""".formatted(apiCallId));
		}

		@ParameterizedTest
		@ValueSource(strings = {
			"{\"schema_version\": 1, \"record_locator\": \"/a\", \"source_field_path\": \"/b\"}",
			"{\"schema_version\": 1, \"api_call_id\": \"%s\", \"record_locator\": \"a\", \"source_field_path\": \"/b\"}",
			"{\"schema_version\": 1, \"api_call_id\": \"%s\", \"record_locator\": \"/a\", \"source_field_path\": \"\"}",
			"{\"schema_version\": 1, \"api_call_id\": \"%s\", \"record_locator\": \"/a\", \"source_field_path\": \"/b\", \"page_no\": 0}",
			"[]"})
		void 출처_위치_계약을_어기면_거절된다(String template) {
			UUID apiCallId = MigrationTestRows.insertApiCall(jdbcTemplate);

			assertThatThrownBy(() -> insertSpecItem(MigrationTestRows.insertOrderPlan(jdbcTemplate), apiCallId, template.formatted(apiCallId)))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 없는_API_호출은_참조할_수_없다() {
			UUID missingApiCallId = UUID.randomUUID();

			assertThatThrownBy(() -> insertProduct(MigrationTestRows.insertOrderPlan(jdbcTemplate), missingApiCallId,
				sourceRef(missingApiCallId, "/a", "/b")))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_order_plan_product_api_call");
		}

		@Test
		void 공사_상세는_발주계획당_한_행이다() {
			UUID apiCallId = MigrationTestRows.insertApiCall(jdbcTemplate);
			UUID orderPlanId = MigrationTestRows.insertOrderPlan(jdbcTemplate);
			insertConstructionDetail(orderPlanId, apiCallId, sourceRef(apiCallId, "/a", "/b"), null);

			assertThatThrownBy(() -> insertConstructionDetail(orderPlanId, apiCallId,
				sourceRef(apiCallId, "/a", "/c"), null))
				.isInstanceOf(DataIntegrityViolationException.class);
		}
	}

	private UUID insertPreSpec(String registrationNo, String rawValues) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO pre_spec (id, source_system, registration_no, observation_version, source_refs_json,
				                      raw_values_json)
				VALUES (?, 'G2B', ?, 1, '[]'::jsonb, ?::jsonb)
				""", id, registrationNo, rawValues);
		return id;
	}

	private void insertAttachment(UUID preSpecId) {
		jdbcTemplate.update("""
				INSERT INTO pre_spec_attachment (id, pre_spec_id, attachment_seq, observation_version, source_url,
				                                 source_refs_json, observed_at)
				VALUES (?, ?, 1, 1, 'https://www.g2b.go.kr/file', '[]'::jsonb, now())
				""", UUID.randomUUID(), preSpecId);
	}

	private UUID insertLicenseLimitGroup() {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO notice_license_limit_group (id, opportunity_revision_id, source_group_no, logical_operator,
				                                        review_required, canonical_item_id)
				VALUES (?, ?, '1', 'OR', false, 'group-1')
				""", id, MigrationTestRows.insertRevision(jdbcTemplate));
		return id;
	}

	private UUID insertLicenseLimit(UUID groupId, String canonicalItemId, String rawValues) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO notice_license_limit (id, notice_license_limit_group_id, source_limit_no, license_limit_name,
				                                  canonical_item_id, raw_values_json)
				VALUES (?, ?, '1', '소프트웨어사업자', ?, ?::jsonb)
				""", id, groupId, canonicalItemId, rawValues);
		return id;
	}

	private void insertAllowedIndustry(UUID licenseLimitId) {
		jdbcTemplate.update("""
				INSERT INTO notice_allowed_industry (id, notice_license_limit_id, item_order, parse_status, source_token,
				                                     canonical_item_id)
				VALUES (?, ?, 0, 'SUCCEEDED', '1468', ?)
				""", UUID.randomUUID(), licenseLimitId, UUID.randomUUID().toString());
	}

	private void insertProduct(UUID orderPlanId, UUID apiCallId, String sourceRef) {
		jdbcTemplate.update("""
				INSERT INTO order_plan_product (id, order_plan_id, item_order, observation_version, api_call_id,
				                                record_locator, source_ref_json, source_field_path)
				VALUES (?, ?, 0, 1, ?, '/response/body/items/0', ?::jsonb, '/prdctClsfcNo')
				""", UUID.randomUUID(), orderPlanId, apiCallId, sourceRef);
	}

	private void insertSpecItem(UUID orderPlanId, UUID apiCallId, String sourceRef) {
		jdbcTemplate.update("""
				INSERT INTO order_plan_spec_item (id, order_plan_id, item_order, item_name, source_name_field,
				                                  source_contents_field, observation_version, api_call_id,
				                                  record_locator, source_ref_json, source_field_path)
				VALUES (?, ?, 0, '규격', '/specNm', '/specCntnts', 1, ?, '/response/body/items/0', ?::jsonb, '/specNm')
				""", UUID.randomUUID(), orderPlanId, apiCallId, sourceRef);
	}

	private void insertConstructionDetail(UUID orderPlanId, UUID apiCallId, String sourceRef, String rawValues) {
		jdbcTemplate.update("""
				INSERT INTO order_plan_construction_detail (id, order_plan_id, observation_refs_json, api_call_id,
				                                            record_locator, source_ref_json, raw_values_json)
				VALUES (?, ?, '[]'::jsonb, ?, '/response/body/items/0', ?::jsonb, ?::jsonb)
				""", UUID.randomUUID(), orderPlanId, apiCallId, sourceRef, rawValues);
	}

	private static String sourceRef(UUID apiCallId, String recordLocator, String sourceFieldPath) {
		return """
			{"schema_version": 1, "api_call_id": "%s", "record_locator": "%s", "source_field_path": "%s"}"""
			.formatted(apiCallId, recordLocator, sourceFieldPath);
	}
}
