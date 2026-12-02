package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * 010 eligibility_rule(V202610291911_02 DOMAIN, V202610291912_02 테이블, V202610291913_02 FK)를 검증한다.
 * 트리 구조는 LOGICAL 그룹 / CONDITION 잎이다(BE3 소비 규칙, AI 동의).
 */
@IntegrationTest
class Be2EligibilityRuleMigrationTest {

	@Autowired
	JdbcTemplate jdbcTemplate;

	@ParameterizedTest
	@ValueSource(strings = {"LOGICAL", "CONDITION"})
	void 노드_종류는_LOGICAL과_CONDITION이다(String ruleKind) {
		assertThat(castsTo("d_eligibility_rule_rule_kind", ruleKind)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = {"GROUP", "LEAF", "EXCEPTION", "UNCLASSIFIED", "logical"})
	void 사전에_없는_노드_종류는_거절한다(String ruleKind) {
		assertThat(castsTo("d_eligibility_rule_rule_kind", ruleKind)).isFalse();
	}

	@ParameterizedTest
	@CsvSource({
		"rule_kind, d_eligibility_rule_rule_kind",
		"logical_operator, d_logical_operator",
		"application_scope, d_application_scope",
		"subject_role, d_subject_role"})
	void 적용_문맥과_연산자는_기존_DOMAIN을_재사용한다(String column, String domain) {
		assertThat(jdbcTemplate.queryForObject("""
				SELECT domain_name FROM information_schema.columns
				WHERE table_schema = 'public' AND table_name = 'eligibility_rule' AND column_name = ?
				""", String.class, column)).isEqualTo(domain);
	}

	@Test
	void 그룹_아래_잎_조건을_같은_공고_버전에_저장한다() {
		UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
		UUID root = insert(revisionId, null, "elig-1", "LOGICAL", "AND", null);
		insert(revisionId, root, "elig-1-1", "CONDITION", null, "{\"subject\":\"company.license\"}");
		UUID notNode = insert(revisionId, root, "elig-1-2", "LOGICAL", "NOT", null);
		insert(revisionId, notNode, "elig-1-2-1", "CONDITION", null, null);

		assertThat(jdbcTemplate.queryForObject(
			"SELECT count(*) FROM eligibility_rule WHERE opportunity_revision_id = ?", Integer.class, revisionId))
			.isEqualTo(4);
	}

	@Test
	void LOGICAL_노드는_연산자가_있어야_한다() {
		UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);

		assertThatThrownBy(() -> insert(revisionId, null, "elig-1", "LOGICAL", null, null))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 상위_조건은_같은_공고_버전에만_둘_수_있다() {
		UUID parentRevisionId = MigrationTestRows.insertRevision(jdbcTemplate);
		UUID parent = insert(parentRevisionId, null, "elig-1", "LOGICAL", "OR", null);
		UUID otherRevisionId = MigrationTestRows.insertRevision(jdbcTemplate);

		assertThatThrownBy(() -> insert(otherRevisionId, parent, "elig-1-1", "CONDITION", null, null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_eligibility_rule_parent");
	}

	@Test
	void 자기_자신을_상위로_지정할_수_없다() {
		UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
		UUID id = insert(revisionId, null, "elig-1", "CONDITION", null, null);

		assertThatThrownBy(() -> jdbcTemplate.update(
			"UPDATE eligibility_rule SET parent_rule_id = id WHERE id = ?", id))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 같은_공고_버전에서_item_id는_한_번만_쓴다() {
		UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
		insert(revisionId, null, "elig-1", "CONDITION", null, null);

		assertThatThrownBy(() -> insert(revisionId, null, "elig-1", "CONDITION", null, null))
			.isInstanceOf(DataIntegrityViolationException.class);
		insert(MigrationTestRows.insertRevision(jdbcTemplate), null, "elig-1", "CONDITION", null, null);
	}

	@ParameterizedTest
	@ValueSource(strings = {"'3'::jsonb", "'[\"A\",\"B\"]'::jsonb", "'{\"min\":1}'::jsonb", "NULL"})
	void 요구값은_스칼라_배열_객체와_SQL_NULL을_허용한다(String value) {
		UUID id = insert(MigrationTestRows.insertRevision(jdbcTemplate), null, "elig-1", "CONDITION", null, null);

		jdbcTemplate.update("UPDATE eligibility_rule SET required_value_json = " + value + " WHERE id = ?", id);
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"required_value_json = 'null'::jsonb", "predicate_json = '[]'::jsonb", "title = ' '", "item_id = ''",
		"canonical_path = ' '", "rule_order = -1", "application_scope = 'JOINT'", "subject_role = 'BIDDER'"})
	void 형식이_틀린_값과_기존_사전_밖_문맥은_거절한다(String assignment) {
		UUID id = insert(MigrationTestRows.insertRevision(jdbcTemplate), null, "elig-1", "CONDITION", null, null);

		assertThatThrownBy(() -> jdbcTemplate.update("UPDATE eligibility_rule SET " + assignment + " WHERE id = ?", id))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void 기준일을_확정하지_못하면_NULL로_저장한다() {
		UUID id = insert(MigrationTestRows.insertRevision(jdbcTemplate), null, "elig-1", "CONDITION", null, null);

		assertThat(jdbcTemplate.queryForObject(
			"SELECT basis_date IS NULL FROM eligibility_rule WHERE id = ?", Boolean.class, id)).isTrue();
	}

	@Test
	void 없는_공고_버전은_거절하고_하위가_있는_조건과_버전은_삭제할_수_없다() {
		assertThatThrownBy(() -> insert(UUID.randomUUID(), null, "elig-1", "CONDITION", null, null))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("fk_eligibility_rule_revision");

		UUID revisionId = MigrationTestRows.insertRevision(jdbcTemplate);
		UUID root = insert(revisionId, null, "elig-1", "LOGICAL", "AND", null);
		insert(revisionId, root, "elig-1-1", "CONDITION", null, null);
		assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM eligibility_rule WHERE id = ?", root))
			.isInstanceOf(DataIntegrityViolationException.class);
		assertThatThrownBy(() -> jdbcTemplate.update("DELETE FROM opportunity_revision WHERE id = ?", revisionId))
			.isInstanceOf(DataIntegrityViolationException.class);
	}

	@Test
	void ERD_인덱스와_FK가_등록된다() {
		assertThat(jdbcTemplate.queryForList(
			"SELECT indexname FROM pg_indexes WHERE tablename = 'eligibility_rule'", String.class))
			.contains("ix_eligibility_rule_parent");
		assertThat(jdbcTemplate.queryForList("""
				SELECT conname FROM pg_constraint WHERE conrelid = 'eligibility_rule'::regclass AND contype = 'f'
				""", String.class))
			.containsExactlyInAnyOrder("fk_eligibility_rule_revision", "fk_eligibility_rule_parent",
				"fk_eligibility_rule_result_set");
	}

	private UUID insert(UUID revisionId, UUID parentId, String itemId, String ruleKind, String logicalOperator,
		String predicateJson) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO eligibility_rule (id, opportunity_revision_id, parent_rule_id, item_id, rule_kind,
				                              logical_operator, rule_order, title, predicate_json, application_scope,
				                              is_mandatory, review_required, canonical_path, subject_role)
				VALUES (?, ?, ?, ?, ?, ?, 0, '참가 자격', ?::jsonb, 'ALL', true, false, ?, 'ANY')
				""", id, revisionId, parentId, itemId, ruleKind, logicalOperator, predicateJson,
			"/eligibility/" + itemId);
		return id;
	}

	private boolean castsTo(String domain, String value) {
		return Boolean.TRUE.equals(jdbcTemplate.queryForObject(
			"SELECT pg_input_is_valid(?, ?)", Boolean.class, value, domain));
	}
}
