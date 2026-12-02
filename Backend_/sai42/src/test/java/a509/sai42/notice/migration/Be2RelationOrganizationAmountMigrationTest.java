package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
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
 * BE2 구현안 DOMAIN(V202610281918_02)과 004·024·025 테이블(V202610281919_02)·FK(V202610281920_02)를 검증한다.
 */
@IntegrationTest
class Be2RelationOrganizationAmountMigrationTest {

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Nested
	class 공고_관계_004 {

		@ParameterizedTest
		@ValueSource(strings = {"CORRECTION", "REPLACEMENT", "RENOTICE", "HAS_APPLICATION_UNIT"})
		void 네_관계_유형으로_저장된다(String relationType) {
			insertRelation(MigrationTestRows.insertRevision(jdbcTemplate), null, relationType, "K-1");
		}

		@ParameterizedTest
		@ValueSource(strings = {"CANCELLATION", "renotice", ""})
		void 사전에_없는_관계_유형은_거절된다(String relationType) {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);

			assertThatThrownBy(() -> insertRelation(revisionId, null, relationType, "K-1"))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("d_relation_type");
		}

		@Test
		void 아직_수집하지_않은_대상은_원천_키만으로_저장하고_지원단위_키는_빈_문자열이_기본값이다() {
			UUID id = insertRelation(MigrationTestRows.insertRevision(jdbcTemplate), null, "RENOTICE", "K-1");

			assertThat(jdbcTemplate.queryForObject(
				"SELECT target_source_unit_key FROM opportunity_relation WHERE id = ?", String.class, id)).isEmpty();
		}

		@Test
		void 같은_버전에서_같은_대상과_관계는_한_번만_저장된다() {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
			insertRelation(revisionId, null, "CORRECTION", "K-1");

			assertThatThrownBy(() -> insertRelation(revisionId, null, "CORRECTION", "K-1"))
				.isInstanceOf(DataIntegrityViolationException.class);
			insertRelation(revisionId, null, "REPLACEMENT", "K-1");
		}

		@Test
		void 출발_버전과_대상_공고는_실제로_있어야_한다() {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);

			insertRelation(revisionId, MigrationTestRows.insertOpportunity(jdbcTemplate), "RENOTICE", "K-1");
			assertThatThrownBy(() -> insertRelation(UUID.randomUUID(), null, "RENOTICE", "K-2"))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_opportunity_relation_revision");
			assertThatThrownBy(() -> insertRelation(revisionId, UUID.randomUUID(), "RENOTICE", "K-3"))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_opportunity_relation_target_opportunity");
		}

		@Test
		void 공백_원천_키와_배열이_아닌_출처는_거절된다() {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
			UUID id = insertRelation(revisionId, null, "RENOTICE", "K-1");

			assertThatThrownBy(() -> jdbcTemplate.update(
				"UPDATE opportunity_relation SET target_source_record_key = ' ' WHERE id = ?", id))
				.isInstanceOf(DataIntegrityViolationException.class);
			assertThatThrownBy(() -> jdbcTemplate.update(
				"UPDATE opportunity_relation SET source_refs_json = '{}'::jsonb WHERE id = ?", id))
				.isInstanceOf(DataIntegrityViolationException.class);
		}
	}

	@Nested
	class 공고_기관_024 {

		@ParameterizedTest
		@ValueSource(strings = {"NOTICE_AGENCY", "DEMAND_AGENCY"})
		void 공고기관과_수요기관_역할로_저장된다(String role) {
			insertOrganization(MigrationTestRows.insertRevision(jdbcTemplate), insertPublicOrganization(), role,
				"org-1");
		}

		@ParameterizedTest
		@ValueSource(strings = {"ORDER_AGENCY", "CONTRACT_AGENCY", "JURISDICTION"})
		void 원천_확인_전인_역할은_아직_거절된다(String role) {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
			UUID publicOrganizationId = insertPublicOrganization();

			assertThatThrownBy(() -> insertOrganization(revisionId, publicOrganizationId, role, "org-1"))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("d_organization_role");
		}

		@Test
		void 같은_기관이라도_역할별_항목은_따로_저장하고_같은_항목_ID는_한_번만_쓴다() {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
			UUID publicOrganizationId = insertPublicOrganization();
			insertOrganization(revisionId, publicOrganizationId, "NOTICE_AGENCY", "notice-agency");
			insertOrganization(revisionId, publicOrganizationId, "DEMAND_AGENCY", "demand-agency");

			assertThatThrownBy(() -> insertOrganization(revisionId, publicOrganizationId, "DEMAND_AGENCY",
				"notice-agency"))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 공공기관과_공고_버전은_실제로_있어야_한다() {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);

			assertThatThrownBy(() -> insertOrganization(revisionId, UUID.randomUUID(), "NOTICE_AGENCY", "org-1"))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_notice_organization_public_organization");
			assertThatThrownBy(() -> insertOrganization(UUID.randomUUID(), insertPublicOrganization(),
				"NOTICE_AGENCY", "org-1"))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_notice_organization_revision");
		}
	}

	@Nested
	class 공고_금액_025 {

		@Test
		void 추정가격과_배정예산은_다른_유형으로_함께_저장되고_원문을_보존한다() {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
			UUID estimated = insertAmount(revisionId, "ESTIMATED_PRICE", new BigDecimal("454545454"), "454545454",
				"presmptPrce");
			UUID allocated = insertAmount(revisionId, "ALLOCATED_BUDGET", new BigDecimal("500000000"), "500000000",
				"asignBdgtAmt");

			assertThat(jdbcTemplate.queryForList(
				"SELECT amount_type FROM notice_amount WHERE id IN (?, ?) ORDER BY amount_type", String.class,
				estimated, allocated)).containsExactly("ALLOCATED_BUDGET", "ESTIMATED_PRICE");
		}

		@Test
		void 해석하지_못한_금액은_원문만_남기고_금액은_비워둘_수_있다() {
			insertAmount(MigrationTestRows.insertRevision(jdbcTemplate), "ESTIMATED_PRICE", null, "금액 미공개",
				"presmptPrce");
		}

		@ParameterizedTest
		@ValueSource(strings = {"VAT_INCLUDED_PRICE", "BASE_PRICE", "estimated_price"})
		void 사전에_없는_금액_유형은_거절된다(String amountType) {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);

			assertThatThrownBy(() -> insertAmount(revisionId, amountType, BigDecimal.ONE, "1", "amount-1"))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("d_notice_amount_amount_type");
		}

		@Test
		void 음수_금액_공백_원문_잘못된_통화는_거절된다() {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
			UUID id = insertAmount(revisionId, "ESTIMATED_PRICE", BigDecimal.ONE, "1", "presmptPrce");

			assertThatThrownBy(() -> jdbcTemplate.update("UPDATE notice_amount SET amount = -1 WHERE id = ?", id))
				.isInstanceOf(DataIntegrityViolationException.class);
			assertThatThrownBy(() -> jdbcTemplate.update("UPDATE notice_amount SET amount_raw = ' ' WHERE id = ?", id))
				.isInstanceOf(DataIntegrityViolationException.class);
			assertThatThrownBy(() -> jdbcTemplate.update("UPDATE notice_amount SET currency = 'krw' WHERE id = ?", id))
				.isInstanceOf(DataIntegrityViolationException.class);
			jdbcTemplate.update("UPDATE notice_amount SET currency = 'KRW' WHERE id = ?", id);
		}

		@Test
		void 같은_버전의_항목_ID는_한_번만_쓰고_버전은_실제로_있어야_한다() {
			UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
			insertAmount(revisionId, "ESTIMATED_PRICE", BigDecimal.ONE, "1", "presmptPrce");

			assertThatThrownBy(() -> insertAmount(revisionId, "ALLOCATED_BUDGET", BigDecimal.ONE, "1", "presmptPrce"))
				.isInstanceOf(DataIntegrityViolationException.class);
			assertThatThrownBy(() -> insertAmount(UUID.randomUUID(), "ESTIMATED_PRICE", BigDecimal.ONE, "1",
				"presmptPrce"))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_notice_amount_revision");
		}
	}

	@Test
	void ERD_인덱스가_생성된다() {
		assertThat(jdbcTemplate.queryForList("""
				SELECT indexname FROM pg_indexes
				WHERE tablename IN ('opportunity_relation', 'notice_organization')
				""", String.class))
			.contains("ix_opp_relation_target", "ix_opp_relation_target_key", "ix_notice_org_public_org");
	}

	private UUID insertRelation(UUID revisionId, UUID targetOpportunityId, String relationType, String recordKey) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO opportunity_relation (id, opportunity_revision_id, target_opportunity_id, relation_type,
				                                  target_source_system, target_source_record_key, source_refs_json,
				                                  verification_status)
				VALUES (?, ?, ?, ?, 'G2B', ?, '[]'::jsonb, 'UNVERIFIED')
				""", id, revisionId, targetOpportunityId, relationType, recordKey);
		return id;
	}

	private UUID insertPublicOrganization() {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO public_organization (id, source_system, organization_code, organization_name, source_refs_json)
				VALUES (?, 'G2B', ?, 'OO공사', '[]'::jsonb)
				""", id, id.toString());
		return id;
	}

	private void insertOrganization(UUID revisionId, UUID publicOrganizationId, String role, String canonicalItemId) {
		jdbcTemplate.update("""
				INSERT INTO notice_organization (id, public_organization_id, opportunity_revision_id, role,
				                                 source_organization_name, canonical_item_id)
				VALUES (?, ?, ?, ?, 'OO공사', ?)
				""", UUID.randomUUID(), publicOrganizationId, revisionId, role, canonicalItemId);
	}

	private UUID insertAmount(UUID revisionId, String amountType, BigDecimal amount, String amountRaw,
		String canonicalItemId) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO notice_amount (id, opportunity_revision_id, amount_type, amount, amount_raw, canonical_item_id)
				VALUES (?, ?, ?, ?, ?, ?)
				""", id, revisionId, amountType, amount, amountRaw, canonicalItemId);
		return id;
	}
}
