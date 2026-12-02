package a509.sai42.notice.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.support.IntegrationTest;

/**
 * BE2(공고·저장·준비) 마이그레이션이 공통 마이그레이션과 함께 적용되는지 검증한다.
 * 객체 목록은 db/migration의 BE2 파일(V*_02__*.sql)과 맞춘다. 파일을 추가하면 이 목록도 같이 고친다.
 */
@IntegrationTest
class Be2MigrationTest {

	private static final List<String> BE2_VERSIONS = List.of(
		"202610281900.02", "202610281901.02", "202610281902.02", "202610281903.02", "202610281904.02",
		"202610281905.02", "202610281906.02", "202610281907.02", "202610281908.02", "202610281909.02",
		"202610281910.02", "202610281911.02", "202610281912.02", "202610281913.02", "202610281914.02",
		"202610281915.02", "202610281916.02", "202610281917.02", "202610281918.02", "202610281919.02",
		"202610281920.02");

	private static final List<String> BE2_DOMAINS = List.of(
		"d_logical_operator", "d_parse_status", "d_actor_type", "d_completion_status", "d_validity_status",
		"d_application_checklists_checklist_status", "d_application_checklists_readiness_status",
		"d_application_checklist_items_item_type", "d_checklist_document_link_status",
		"d_checklist_item_status_events_before_status", "d_checklist_item_status_events_after_status",
		"d_opportunity_deadlines_schedule_type", "d_company_deadline_states_completion_method",
		"d_opportunity_kind", "d_unit_type", "d_overall_status", "d_history_completeness",
		"d_opportunity_record_status", "d_relation_type", "d_organization_role", "d_notice_amount_amount_type");

	private static final List<String> BE2_TABLES = List.of(
		"opportunity", "evaluation_criterion", "pre_spec_attachment", "public_organization", "notice_base_amount",
		"notice_license_limit_group", "notice_allowed_industry", "notice_region_limit", "notice_change_history",
		"submission_requirements", "application_checklists", "application_checklist_items",
		"application_checklist_item_evidence", "saved_opportunities", "checklist_document_links",
		"checklist_item_status_events", "opportunity_deadlines", "company_deadline_states",
		"application_checklist_verifications", "preparation_status_events", "opportunity_revision",
		"notice_outbox_events", "evidence_span", "pre_spec", "notice_license_limit", "order_plan_product",
		"order_plan_spec_item", "order_plan_construction_detail", "opportunity_relation", "notice_organization",
		"notice_amount");

	private static final List<String> BE2_FOREIGN_KEYS = List.of(
		"fk_evaluation_criterion_parent", "fk_acl_items_checklist", "fk_acl_items_submission_requirement",
		"fk_acl_item_evidence_item", "fk_checklist_document_links_item", "fk_checklist_item_status_events_item",
		"fk_company_deadline_states_deadline", "fk_company_deadline_states_checklist_item",
		"fk_acl_verifications_checklist", "fk_preparation_status_events_checklist",
		"fk_application_checklists_opportunity", "fk_saved_opportunities_opportunity",
		"fk_opportunity_revision_opportunity", "fk_opportunity_revision_parent", "fk_notice_outbox_events_opportunity",
		"fk_evaluation_criterion_revision", "fk_notice_base_amount_revision", "fk_notice_license_limit_group_revision",
		"fk_notice_region_limit_revision", "fk_notice_change_history_revision", "fk_submission_requirements_revision",
		"fk_application_checklists_current_revision", "fk_acl_items_origin_revision",
		"fk_opportunity_deadlines_revision", "fk_acl_verifications_revision", "fk_preparation_status_events_revision",
		"fk_opportunity_deadlines_evidence_span", "fk_pre_spec_attachment_pre_spec", "fk_notice_license_limit_group",
		"fk_notice_allowed_industry_license_limit", "fk_order_plan_product_api_call", "fk_order_plan_spec_item_api_call",
		"fk_order_plan_construction_detail_api_call", "fk_opportunity_relation_revision",
		"fk_opportunity_relation_target_opportunity", "fk_notice_organization_public_organization",
		"fk_notice_organization_revision", "fk_notice_amount_revision");

	/** 003·139가 다시 만들지 않고 재사용하는 공통 DOMAIN(V202610271320_00). {테이블, 컬럼, DOMAIN} */
	private static final List<List<String>> SHARED_DOMAIN_COLUMNS = List.of(
		List.of("opportunity_revision", "revision_status", "d_revision_status"),
		List.of("notice_outbox_events", "producer", "d_outbox_producer"),
		List.of("notice_outbox_events", "data_basis", "d_data_basis"),
		List.of("notice_outbox_events", "trigger_type", "d_reanalysis_trigger"),
		List.of("notice_outbox_events", "change_type", "d_reanalysis_change_type"),
		List.of("notice_outbox_events", "delivery_status", "d_delivery_status"),
		List.of("notice_outbox_events", "disposition", "d_dispatch_disposition"));

	private static final List<String> UPDATED_AT_TRIGGER_TABLES = List.of(
		"opportunity", "application_checklists", "application_checklist_items", "checklist_document_links",
		"company_deadline_states", "opportunity_revision", "notice_outbox_events");

	private static final String VALID_QUALITY_STATE = """
		{"collection_status":"SUCCEEDED","extraction_status":"RUNNING",
		 "normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}""";

	@Autowired
	JdbcTemplate jdbcTemplate;

	@Autowired
	Flyway flyway;

	@Test
	void 공통_마이그레이션과_BE2_마이그레이션이_모두_적용되고_검증을_통과한다() {
		List<String> failed = jdbcTemplate.queryForList(
			"SELECT version FROM flyway_schema_history WHERE NOT success", String.class);
		List<String> be2Versions = jdbcTemplate.queryForList(
			"SELECT version FROM flyway_schema_history WHERE success AND version LIKE '%.02' ORDER BY installed_rank",
			String.class);

		assertThat(failed).isEmpty();
		assertThat(be2Versions).containsAll(BE2_VERSIONS);
		assertThat(flyway.validateWithResult().validationSuccessful).isTrue();
	}

	@Test
	void BE2_DOMAIN_테이블_외래키가_생성된다() {
		assertThat(jdbcTemplate.queryForList("""
				SELECT t.typname FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace
				WHERE t.typtype = 'd' AND n.nspname = 'public'
				""", String.class)).containsAll(BE2_DOMAINS);
		assertThat(jdbcTemplate.queryForList(
			"SELECT tablename FROM pg_tables WHERE schemaname = 'public'", String.class)).containsAll(BE2_TABLES);
		assertThat(jdbcTemplate.queryForList(
			"SELECT conname FROM pg_constraint WHERE contype = 'f'", String.class)).containsAll(BE2_FOREIGN_KEYS);
	}

	@Test
	void updated_at_트리거가_ERD_지정_테이블에_설치된다() {
		List<String> tables = jdbcTemplate.queryForList("""
				SELECT c.relname FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid
				WHERE t.tgname = 'tg_touch_updated_at' AND NOT t.tgisinternal
				""", String.class);

		assertThat(tables).containsAll(UPDATED_AT_TRIGGER_TABLES);
	}

	@Test
	void 공고_버전과_outbox는_공통_DOMAIN을_재사용한다() {
		for (List<String> column : SHARED_DOMAIN_COLUMNS) {
			assertThat(jdbcTemplate.queryForObject("""
					SELECT domain_name FROM information_schema.columns
					WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
					""", String.class, column.get(0), column.get(1))).as(column.toString()).isEqualTo(column.get(2));
		}
	}

	@Test
	void 준비를_수정하면_updated_at이_갱신된다() {
		Instant yesterday = Instant.now().minus(1, ChronoUnit.DAYS);
		UUID opportunityId = insertOpportunity("ACTIVE");
		UUID id = insertApplicationChecklist(opportunityId, insertRevision(opportunityId), "IN_PROGRESS", yesterday);

		jdbcTemplate.update("UPDATE application_checklists SET lock_version = lock_version + 1 WHERE id = ?", id);

		Instant after = jdbcTemplate.queryForObject(
			"SELECT updated_at FROM application_checklists WHERE id = ?", Instant.class, id);
		assertThat(after).isAfter(yesterday);
	}

	@Test
	void DOMAIN_허용값이_아닌_상태는_저장할_수_없다() {
		UUID opportunityId = insertOpportunity("ACTIVE");
		UUID revisionId = insertRevision(opportunityId);

		assertThatThrownBy(() -> insertApplicationChecklist(opportunityId, revisionId, "DONE", Instant.now()))
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining("d_application_checklists_checklist_status");
	}

	@Nested
	class 공고_002 {

		@ParameterizedTest
		@ValueSource(strings = {"ACTIVE", "CANCELLED"})
		void 확정된_record_status는_저장된다(String recordStatus) {
			UUID id = insertOpportunity(recordStatus);

			assertThat(jdbcTemplate.queryForObject(
				"SELECT record_status FROM opportunity WHERE id = ?", String.class, id)).isEqualTo(recordStatus);
		}

		@ParameterizedTest
		@ValueSource(strings = {"OPEN", "CLOSED", "UNKNOWN", "SOURCE_MISSING"})
		void 계산_상태와_미확정_값은_record_status로_저장할_수_없다(String recordStatus) {
			assertThatThrownBy(() -> insertOpportunity(recordStatus))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("d_opportunity_record_status");
		}

		@Test
		void record_status에는_DB_기본값이_없다() {
			assertThatThrownBy(() -> jdbcTemplate.update("""
					INSERT INTO opportunity (id, source_system, first_seen_at, last_seen_at, opportunity_kind, unit_type,
					                         source_record_key)
					VALUES (?, 'G2B', now(), now(), 'PROCUREMENT', 'ANNOUNCEMENT', ?)
					""", UUID.randomUUID(), UUID.randomUUID().toString()))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("record_status");
		}

		@Test
		void 같은_원천_업무_키는_한_번만_저장된다() {
			String recordKey = UUID.randomUUID().toString();
			insertOpportunity(UUID.randomUUID(), recordKey, "ANNOUNCEMENT", "", "ACTIVE");

			assertThatThrownBy(() -> insertOpportunity(UUID.randomUUID(), recordKey, "ANNOUNCEMENT", "", "ACTIVE"))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 공고_단위는_지원단위_키를_가질_수_없다() {
			String recordKey = UUID.randomUUID().toString();

			assertThatThrownBy(() -> insertOpportunity(UUID.randomUUID(), recordKey, "ANNOUNCEMENT", "U-1", "ACTIVE"))
				.isInstanceOf(DataIntegrityViolationException.class);
			insertOpportunity(UUID.randomUUID(), recordKey, "APPLICATION_UNIT", "U-1", "ACTIVE");
		}

		@Test
		void 없는_공고를_참조하는_준비와_저장은_거절된다() {
			UUID missingOpportunityId = UUID.randomUUID();
			UUID revisionId = insertRevision(insertOpportunity("ACTIVE"));

			assertThatThrownBy(() -> insertApplicationChecklist(missingOpportunityId, revisionId, "IN_PROGRESS",
				Instant.now()))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_application_checklists_opportunity");
			assertThatThrownBy(() -> jdbcTemplate.update("""
					INSERT INTO saved_opportunities (id, company_id, saved_by_user_id, opportunity_id, saved_at,
					                                 is_active, is_test_data)
					VALUES (?, ?, ?, ?, now(), true, false)
					""", UUID.randomUUID(), MigrationTestRows.insertCompany(jdbcTemplate),
				MigrationTestRows.insertUser(jdbcTemplate), missingOpportunityId))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_saved_opportunities_opportunity");
		}
	}

	@Nested
	class 품질_상태_JSON_검증_함수 {

		@Test
		void 필수_키_4개가_허용값이면_true다() {
			assertThat(checkQualityState(VALID_QUALITY_STATE)).isTrue();
		}

		@Test
		void 추가_키는_제한하지_않는다() {
			assertThat(checkQualityState("""
				{"collection_status":"SUCCEEDED","extraction_status":"SUCCEEDED",
				 "normalization_status":"NOT_APPLICABLE","review_status":"APPROVED","note":"extra"}""")).isTrue();
		}

		@ParameterizedTest
		@ValueSource(strings = {
			// 필수 키 누락
			"{\"collection_status\":\"SUCCEEDED\",\"extraction_status\":\"SUCCEEDED\",\"normalization_status\":\"SUCCEEDED\"}",
			// JSON null 값
			"{\"collection_status\":null,\"extraction_status\":\"SUCCEEDED\",\"normalization_status\":\"SUCCEEDED\",\"review_status\":\"APPROVED\"}",
			// 문자열이 아닌 타입
			"{\"collection_status\":1,\"extraction_status\":\"SUCCEEDED\",\"normalization_status\":\"SUCCEEDED\",\"review_status\":\"APPROVED\"}",
			// 단계 상태 허용값 위반(review 사전 값)
			"{\"collection_status\":\"APPROVED\",\"extraction_status\":\"SUCCEEDED\",\"normalization_status\":\"SUCCEEDED\",\"review_status\":\"APPROVED\"}",
			// 검수 상태 허용값 위반(단계 사전 값)
			"{\"collection_status\":\"SUCCEEDED\",\"extraction_status\":\"SUCCEEDED\",\"normalization_status\":\"SUCCEEDED\",\"review_status\":\"SUCCEEDED\"}",
			// 객체가 아닌 입력
			"null", "[]", "\"SUCCEEDED\""
		})
		void 구조나_값이_틀리면_false다(String doc) {
			assertThat(checkQualityState(doc)).isFalse();
		}

		@Test
		void SQL_NULL_입력은_STRICT에_따라_NULL을_반환한다() {
			assertThat(jdbcTemplate.queryForObject("SELECT fn_check_quality_state_json(NULL)", Boolean.class)).isNull();
		}

		@Test
		void IMMUTABLE_STRICT로_선언된다() {
			assertThat(jdbcTemplate.queryForObject("""
					SELECT provolatile = 'i' AND proisstrict FROM pg_proc
					WHERE proname = 'fn_check_quality_state_json' AND pg_get_function_identity_arguments(oid) = 'doc jsonb'
					""", Boolean.class)).isTrue();
		}

		private Boolean checkQualityState(String doc) {
			return jdbcTemplate.queryForObject("SELECT fn_check_quality_state_json(?::jsonb)", Boolean.class, doc);
		}
	}

	@Nested
	class 공고_버전_003 {

		@ParameterizedTest
		@ValueSource(strings = {"DRAFT", "FINALIZED"})
		void 공통_DOMAIN의_버전_상태로_저장된다(String revisionStatus) {
			UUID id = insertRevision(insertOpportunity("ACTIVE"), 1, null, "hash", revisionStatus, VALID_QUALITY_STATE,
				null);

			assertThat(jdbcTemplate.queryForObject(
				"SELECT revision_status FROM opportunity_revision WHERE id = ?", String.class, id)).isEqualTo(revisionStatus);
		}

		@Test
		void 버전_상태_사전에_없는_값은_거절된다() {
			UUID opportunityId = insertOpportunity("ACTIVE");

			assertThatThrownBy(() -> insertRevision(opportunityId, 1, null, "hash", "PUBLISHED", VALID_QUALITY_STATE, null))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("d_revision_status");
		}

		@Test
		void 확정_버전은_확정_시각이_필요하다() {
			UUID opportunityId = insertOpportunity("ACTIVE");

			assertThatThrownBy(() -> jdbcTemplate.update(INSERT_REVISION, UUID.randomUUID(), opportunityId, 1L, null,
				"hash", VALID_QUALITY_STATE, "FINALIZED", null, null))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 품질_상태_JSON이_계약과_다르면_거절된다() {
			UUID opportunityId = insertOpportunity("ACTIVE");

			assertThatThrownBy(() -> insertRevision(opportunityId, 1, null, "hash", "DRAFT",
				"{\"collection_status\":\"SUCCEEDED\"}", null))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("quality_state_json");
		}

		@Test
		void 같은_공고의_버전_번호는_한_번만_쓴다() {
			UUID opportunityId = insertOpportunity("ACTIVE");
			insertRevision(opportunityId, 1, "000", "hash-1", "DRAFT", VALID_QUALITY_STATE, null);

			assertThatThrownBy(() -> insertRevision(opportunityId, 1, "001", "hash-2", "DRAFT", VALID_QUALITY_STATE, null))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 차수가_없어도_같은_입력은_NULL끼리_중복으로_본다() {
			UUID opportunityId = insertOpportunity("ACTIVE");
			insertRevision(opportunityId, 1, null, "same-hash", "DRAFT", VALID_QUALITY_STATE, null);

			assertThatThrownBy(() -> insertRevision(opportunityId, 2, null, "same-hash", "DRAFT", VALID_QUALITY_STATE,
				null))
				.isInstanceOf(DataIntegrityViolationException.class);
			insertRevision(opportunityId, 2, null, "other-hash", "DRAFT", VALID_QUALITY_STATE, null);
		}

		@Test
		void 공백_차수는_NULL과_구분해_거절한다() {
			UUID opportunityId = insertOpportunity("ACTIVE");

			assertThatThrownBy(() -> insertRevision(opportunityId, 1, " ", "hash", "DRAFT", VALID_QUALITY_STATE, null))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 없는_공고와_없는_부모_버전은_참조할_수_없다() {
			UUID opportunityId = insertOpportunity("ACTIVE");

			assertThatThrownBy(() -> insertRevision(UUID.randomUUID(), 1, null, "hash", "DRAFT", VALID_QUALITY_STATE,
				null))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_opportunity_revision_opportunity");
			assertThatThrownBy(() -> insertRevision(opportunityId, 1, null, "hash", "DRAFT", VALID_QUALITY_STATE,
				UUID.randomUUID()))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_opportunity_revision_parent");
		}

		@Test
		void 자기_자신을_부모_버전으로_둘_수_없다() {
			UUID opportunityId = insertOpportunity("ACTIVE");
			UUID id = UUID.randomUUID();

			assertThatThrownBy(() -> jdbcTemplate.update(INSERT_REVISION, id, opportunityId, 1L, null, "hash",
				VALID_QUALITY_STATE, "DRAFT", null, id))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 버전을_수정하면_updated_at이_갱신된다() {
			UUID id = insertRevision(insertOpportunity("ACTIVE"));

			jdbcTemplate.update("UPDATE opportunity_revision SET notice_title = '정정 공고' WHERE id = ?", id);

			assertThat(jdbcTemplate.queryForObject(
				"SELECT updated_at > created_at FROM opportunity_revision WHERE id = ?", Boolean.class, id)).isTrue();
		}

		@Test
		void 공고_버전을_참조하는_BE2_테이블은_없는_버전을_거절한다() {
			UUID opportunityId = insertOpportunity("ACTIVE");

			assertThatThrownBy(() -> insertApplicationChecklist(opportunityId, UUID.randomUUID(), "IN_PROGRESS",
				Instant.now()))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_application_checklists_current_revision");
		}
	}

	@Nested
	class 공고_outbox_139 {

		@Test
		void 새_이벤트는_QUEUED_0회_최대_8회로_시작한다() {
			UUID id = insertOutbox(insertOpportunity("ACTIVE"), 1L, "PUBLIC_ONLY");

			assertThat(jdbcTemplate.queryForMap(
				"SELECT delivery_status, attempt_count, max_attempts FROM notice_outbox_events WHERE id = ?", id))
				.containsEntry("delivery_status", "QUEUED")
				.containsEntry("attempt_count", 0)
				.containsEntry("max_attempts", 8);
		}

		@Test
		void 같은_공고_버전은_basis별로_한_행씩_만든다() {
			UUID opportunityId = insertOpportunity("ACTIVE");
			insertOutbox(opportunityId, 1L, "PUBLIC_ONLY");
			insertOutbox(opportunityId, 1L, "COMPANY_SHARED");

			assertThatThrownBy(() -> insertOutbox(opportunityId, 1L, "PUBLIC_ONLY"))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("uqx_ntc_outbox_revision_basis");
		}

		@Test
		void 생산자는_BE2만_허용한다() {
			UUID opportunityId = insertOpportunity("ACTIVE");

			assertThatThrownBy(() -> jdbcTemplate.update(INSERT_OUTBOX, UUID.randomUUID(), "BE1",
				"notice.version.created.v1", opportunityId, "PUBLIC_ONLY", "NOTICE_VERSION_CREATED", "ADDED", 1L))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@ParameterizedTest
		@ValueSource(strings = {"notice.version.created", "Notice.version.created.v1", "notice.v1"})
		void 이벤트_이름_형식이_틀리면_거절된다(String eventType) {
			UUID opportunityId = insertOpportunity("ACTIVE");

			assertThatThrownBy(() -> jdbcTemplate.update(INSERT_OUTBOX, UUID.randomUUID(), "BE2", eventType,
				opportunityId, "PUBLIC_ONLY", "NOTICE_VERSION_CREATED", "ADDED", 1L))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 공고_버전_이벤트는_버전_번호와_변경_유형이_필요하다() {
			UUID opportunityId = insertOpportunity("ACTIVE");

			assertThatThrownBy(() -> jdbcTemplate.update(INSERT_OUTBOX, UUID.randomUUID(), "BE2",
				"notice.version.created.v1", opportunityId, "PUBLIC_ONLY", "NOTICE_VERSION_CREATED", "ADDED", null))
				.isInstanceOf(DataIntegrityViolationException.class);
			assertThatThrownBy(() -> jdbcTemplate.update(INSERT_OUTBOX, UUID.randomUUID(), "BE2",
				"notice.version.created.v1", opportunityId, "PUBLIC_ONLY", "NOTICE_VERSION_CREATED", null, 1L))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 전달_완료는_작업_ID_처리결과_전달_시각이_함께_있어야_한다() {
			UUID id = insertOutbox(insertOpportunity("ACTIVE"), 1L, "PUBLIC_ONLY");

			assertThatThrownBy(() -> jdbcTemplate.update(
				"UPDATE notice_outbox_events SET delivery_status = 'DELIVERED' WHERE id = ?", id))
				.isInstanceOf(DataIntegrityViolationException.class);
			jdbcTemplate.update("""
					UPDATE notice_outbox_events
					SET delivery_status = 'DELIVERED', analysis_job_id = ?, disposition = 'CREATED', delivered_at = now()
					WHERE id = ?
					""", UUID.randomUUID(), id);
		}

		@Test
		void 실패_상태는_마지막_오류가_필요하다() {
			UUID id = insertOutbox(insertOpportunity("ACTIVE"), 1L, "PUBLIC_ONLY");

			assertThatThrownBy(() -> jdbcTemplate.update(
				"UPDATE notice_outbox_events SET delivery_status = 'FAILED' WHERE id = ?", id))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void lease_토큰과_만료_시각은_함께_있어야_한다() {
			UUID id = insertOutbox(insertOpportunity("ACTIVE"), 1L, "PUBLIC_ONLY");

			assertThatThrownBy(() -> jdbcTemplate.update(
				"UPDATE notice_outbox_events SET delivery_status = 'DELIVERING', lease_token = ? WHERE id = ?",
				UUID.randomUUID(), id))
				.isInstanceOf(DataIntegrityViolationException.class);
		}

		@Test
		void 없는_공고는_참조할_수_없다() {
			assertThatThrownBy(() -> insertOutbox(UUID.randomUUID(), 1L, "PUBLIC_ONLY"))
				.isInstanceOf(DataIntegrityViolationException.class)
				.hasMessageContaining("fk_notice_outbox_events_opportunity");
		}

		private UUID insertOutbox(UUID opportunityId, Long noticeVersionNo, String dataBasis) {
			UUID id = UUID.randomUUID();
			jdbcTemplate.update(INSERT_OUTBOX, id, "BE2", "notice.version.created.v1", opportunityId, dataBasis,
				"NOTICE_VERSION_CREATED", "ADDED", noticeVersionNo);
			return id;
		}
	}

	private static final String INSERT_REVISION = """
		INSERT INTO opportunity_revision (id, opportunity_id, revision_no, source_notice_order, notice_title,
		                                  schema_version, structure_version, input_hash, canonical_hash,
		                                  canonical_payload, input_source_refs_json, input_components_json, quality_state_json, overall_status,
		                                  current_transition_seq, history_completeness, revision_status, finalized_at,
		                                  parent_opportunity_revision_id)
		VALUES (?, ?, ?, ?, '테스트 공고', '1', 'v1', ?, 'canonical', '{}'::jsonb, '[]'::jsonb, '{"schema":"1","components":{"list_item":{"status":"NOT_COLLECTED","content_sha256":null},"basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},"license_limit":{"status":"NOT_COLLECTED","content_sha256":null},"participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}'::jsonb, ?::jsonb,
		        'NOT_READY', 1, 'COMPLETE', ?, ?, ?)
		""";

	private static final String INSERT_OUTBOX = """
		INSERT INTO notice_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, opportunity_id,
		                                  data_basis, trigger_type, change_type, source_notice_version_no,
		                                  payload_json, occurred_at)
		VALUES (?, ?, ?, 'OPPORTUNITY_REVISION', gen_random_uuid(), ?, ?, ?, ?, ?, '{}'::jsonb, now())
		""";

	private UUID insertRevision(UUID opportunityId) {
		return insertRevision(opportunityId, 1, null, UUID.randomUUID().toString(), "DRAFT", VALID_QUALITY_STATE, null);
	}

	private UUID insertRevision(UUID opportunityId, long revisionNo, String sourceNoticeOrder, String inputHash,
		String revisionStatus, String qualityState, UUID parentRevisionId) {
		UUID id = UUID.randomUUID();
		Timestamp finalizedAt = "FINALIZED".equals(revisionStatus) ? Timestamp.from(Instant.now()) : null;
		jdbcTemplate.update(INSERT_REVISION, id, opportunityId, revisionNo, sourceNoticeOrder, inputHash, qualityState,
			revisionStatus, finalizedAt, parentRevisionId);
		return id;
	}

	private UUID insertOpportunity(String recordStatus) {
		return insertOpportunity(UUID.randomUUID(), UUID.randomUUID().toString(), "ANNOUNCEMENT", "", recordStatus);
	}

	private UUID insertOpportunity(UUID id, String sourceRecordKey, String unitType, String sourceUnitKey,
		String recordStatus) {
		jdbcTemplate.update("""
				INSERT INTO opportunity (id, source_system, first_seen_at, last_seen_at, record_status, opportunity_kind,
				                         unit_type, source_record_key, source_unit_key)
				VALUES (?, 'G2B', now(), now(), ?, 'PROCUREMENT', ?, ?, ?)
				""", id, recordStatus, unitType, sourceRecordKey, sourceUnitKey);
		return id;
	}

	private UUID insertApplicationChecklist(UUID opportunityId, UUID revisionId, String checklistStatus,
		Instant updatedAt) {
		UUID id = UUID.randomUUID();
		jdbcTemplate.update("""
				INSERT INTO application_checklists (id, company_id, opportunity_id, checklist_status, started_at,
				                                    is_active, readiness_status, readiness_basis_json, lock_version,
				                                    updated_at, current_opportunity_revision_id)
				VALUES (?, ?, ?, ?, ?, true, 'NOT_VERIFIED', '{}'::jsonb, 0, ?, ?)
				""", id, MigrationTestRows.insertCompany(jdbcTemplate), opportunityId, checklistStatus,
			Timestamp.from(Instant.now()),
			Timestamp.from(updatedAt), revisionId);
		return id;
	}
}
