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
 * AI 대화 테이블(115~119)의 DB 제약을 확인한다.
 * 소유자 권한·메시지/인용 범위·응답 유형별 연결은 서비스 규칙이고(docs/backend/service-rules.md),
 * 여기서는 틀리기 쉬운 DB 제약과 다른 모듈(`notice` 공고·근거, `analysis` 분석) 테이블을 가리키는 FK를 본다.
 */
@IntegrationTest
class Be1AiChatSchemaTest {

	private static final String INPUT_COMPONENTS = """
			{"schema":"1","components":{
			 "list_item":{"status":"NOT_COLLECTED","content_sha256":null},
			 "basis_amount":{"status":"NOT_COLLECTED","content_sha256":null},
			 "license_limit":{"status":"NOT_COLLECTED","content_sha256":null},
			 "participation_region":{"status":"NOT_COLLECTED","content_sha256":null}}}""";

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void AI_대화_테이블이_모두_생성된다() {
		List<String> tables = jdbc.queryForList("""
				SELECT table_name FROM information_schema.tables
				WHERE table_schema = current_schema() AND table_name IN
				      ('ai_conversations', 'ai_messages', 'ai_message_evidence_links', 'information_requests',
				       'information_request_responses')
				""", String.class);

		assertThat(tables).hasSize(5);
	}

	// 115

	@Test
	void 공고_대화만_공고를_가리키고_활성_공고_대화는_소유자별_하나다() {
		UUID company = insertCompany();
		UUID owner = insertUser();
		UUID opportunity = insertOpportunity();

		assertRejected(() -> insertConversation(company, owner, "NOTICE", null, "ACTIVE"), "ck_ai_conv_notice_opportunity");
		assertRejected(() -> insertConversation(company, owner, "GENERAL", opportunity, "ACTIVE"),
			"ck_ai_conv_notice_opportunity");

		insertConversation(company, owner, "NOTICE", opportunity, "ACTIVE");
		assertRejected(() -> insertConversation(company, owner, "NOTICE", opportunity, "ACTIVE"), "uqx_ai_conv_active");
		insertConversation(company, owner, "NOTICE", opportunity, "CLOSED");
		insertConversation(company, owner, "GENERAL", null, "ACTIVE");
		insertConversation(company, owner, "GENERAL", null, "ACTIVE");
	}

	@Test
	void 공고_대화는_있는_공고만_가리키고_대화가_있는_공고는_지울_수_없다() {
		UUID company = insertCompany();
		UUID owner = insertUser();
		UUID opportunity = insertOpportunity();

		assertRejected(() -> insertConversation(company, owner, "NOTICE", UUID.randomUUID(), "ACTIVE"),
			"fk_ai_conv_opportunity");
		insertConversation(company, owner, "NOTICE", opportunity, "ACTIVE");
		assertRejected(() -> jdbc.update("DELETE FROM opportunity WHERE id = ?", opportunity), "fk_ai_conv_opportunity");
	}

	// 116

	@Test
	void 분석을_가리키는_메시지는_공고와_프로필_버전도_가져야_한다() {
		UUID conversation = insertConversation(insertCompany(), insertUser(), "GENERAL", null, "ACTIVE");

		assertRejected(() -> insertMessage(conversation, 1, "ASSISTANT", null, UUID.randomUUID(), null, null),
			"ck_ai_messages_analysis_versions");
		insertMessage(conversation, 1, "ASSISTANT", null, null, null, null);
		assertRejected(() -> insertMessage(conversation, 1, "ASSISTANT", null, null, null, null),
			"uq_ai_messages_sequence");
	}

	@Test
	void 같은_대화에서_USER_메시지_재전송_ID는_한_번만_저장한다() {
		UUID conversation = insertConversation(insertCompany(), insertUser(), "GENERAL", null, "ACTIVE");
		UUID clientMessageId = UUID.randomUUID();

		insertMessage(conversation, 1, "USER", clientMessageId, null, null, null);
		assertRejected(() -> insertMessage(conversation, 2, "USER", clientMessageId, null, null, null),
			"uqx_ai_message_client");
	}

	@Test
	void 메시지의_공고_버전은_있는_버전만_가리킨다() {
		UUID conversation = insertConversation(insertCompany(), insertUser(), "GENERAL", null, "ACTIVE");
		UUID revision = insertRevision(insertOpportunity());

		assertRejected(() -> insertMessage(conversation, 1, "ASSISTANT", null, null, UUID.randomUUID(), null),
			"fk_ai_messages_opportunity_revision");
		insertMessage(conversation, 1, "ASSISTANT", null, null, revision, null);
	}

	@Test
	void 메시지의_분석은_그_분석의_공고_버전_프로필_버전과_같은_조합만_가리킨다() {
		UUID conversation = insertConversation(insertCompany(), insertUser(), "GENERAL", null, "ACTIVE");
		UUID revision = insertRevision(insertApplicationUnit());
		UUID otherRevision = insertRevision(insertApplicationUnit());
		UUID profile = insertProfileRevision(conversation, 1);
		UUID otherProfile = insertProfileRevision(conversation, 2);
		UUID analysis = insertAnalysis(revision, profile);

		assertRejected(() -> insertMessage(conversation, 1, "ASSISTANT", null, UUID.randomUUID(), revision, profile),
			"fk_ai_messages_analysis");
		assertRejected(() -> insertMessage(conversation, 1, "ASSISTANT", null, analysis, otherRevision, profile),
			"fk_ai_messages_analysis");
		assertRejected(() -> insertMessage(conversation, 1, "ASSISTANT", null, analysis, revision, otherProfile),
			"fk_ai_messages_analysis");
		insertMessage(conversation, 1, "ASSISTANT", null, analysis, revision, profile);
	}

	// 117

	@Test
	void 인용은_공고_원문과_프로필_근거_중_정확히_하나다() {
		UUID message = insertMessage(insertConversation(insertCompany(), insertUser(), "GENERAL", null, "ACTIVE"), 1,
			"ASSISTANT", null, null, null, null);

		assertRejected(() -> insertCitation(message, 0, null), "ck_ai_citation_one_source");
		insertCitation(message, 0, insertEvidenceSpan(insertRevision(insertOpportunity())));
	}

	@Test
	void 공고_원문_인용은_있는_근거_구간만_가리킨다() {
		UUID message = insertMessage(insertConversation(insertCompany(), insertUser(), "GENERAL", null, "ACTIVE"), 1,
			"ASSISTANT", null, null, null, null);

		assertRejected(() -> insertCitation(message, 0, UUID.randomUUID()), "fk_ai_citation_evidence_span");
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
		jdbc.update("""
				INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
				                   account_status, email_verified_at)
				VALUES (?, ?, 'sai42.kr', '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
				""", id, "user-" + id + "@sai42.kr");
		return id;
	}

	// 002 공고
	private UUID insertOpportunity() {
		return insertOpportunity("ANNOUNCEMENT", "");
	}

	// 분석은 신청 단위 공고만 대상이다
	private UUID insertApplicationUnit() {
		return insertOpportunity("APPLICATION_UNIT", "1");
	}

	private UUID insertOpportunity(String unitType, String unitKey) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO opportunity (id, source_system, first_seen_at, last_seen_at, record_status, opportunity_kind,
				                         unit_type, source_record_key, source_unit_key)
				VALUES (?, 'G2B', now(), now(), 'ACTIVE', 'PROCUREMENT', ?, ?, ?)
				""", id, unitType, id.toString(), unitKey);
		return id;
	}

	// 003 공고 버전
	private UUID insertRevision(UUID opportunity) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO opportunity_revision (id, opportunity_id, revision_no, notice_title, schema_version,
				                                  structure_version, input_hash, canonical_hash, canonical_payload,
				                                  input_source_refs_json, quality_state_json, overall_status,
				                                  current_transition_seq, history_completeness, revision_status,
				                                  finalized_at, input_components_json)
				VALUES (?, ?, 1, '테스트 공고', '1', 'v1', 'input', 'canonical', '{}', '[]',
				        '{"collection_status":"SUCCEEDED","extraction_status":"RUNNING",
				          "normalization_status":"NOT_STARTED","review_status":"UNREVIEWED"}',
				        'NOT_READY', 1, 'COMPLETE', 'FINALIZED', now(), ?::jsonb)
				""", id, opportunity, INPUT_COMPONENTS);
		return id;
	}

	// 공고 문서와 근거 구간
	private UUID insertEvidenceSpan(UUID revision) {
		UUID document = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO document (id, opportunity_revision_id, source_document_key, document_role, original_name,
				                      source_refs_json, download_status, extraction_status, document_status)
				VALUES (?, ?, 'test', 'STANDARD_NOTICE', '공고서.pdf', '[]', 'PENDING', 'NOT_STARTED', 'ACTIVE')
				""", document, revision);
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO evidence_span (id, document_id, span_key, quote_text, location_json, content_hash,
				                           availability_status)
				VALUES (?, ?, 'block-1', '원문 근거', '{"page":1}',
				        encode(sha256(convert_to('원문 근거', 'UTF8')), 'hex'), 'AVAILABLE')
				""", id, document);
		return id;
	}

	// 101 분석(진행 중)
	private UUID insertAnalysis(UUID revision, UUID profile) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_opportunity_analyses (id, opportunity_revision_id, company_profile_revision_id,
				                                          data_basis, analysis_status, request_sequence,
				                                          publication_outcome, policy_version, model_version,
				                                          prompt_version, input_hash, fixed_input_json,
				                                          target_item_ids_json, application_context_json)
				VALUES (?, ?, ?, 'PUBLIC_ONLY', 'RUNNING', 1, 'PENDING', 'v1', 'test', 'v1', 'hash', '{}', '[]',
				        '{"schema_version":1,"application_role":"PARTICIPATING_COMPANY","application_scope":"SINGLE"}')
				""", id, revision, profile);
		return id;
	}

	private UUID insertConversation(UUID company, UUID owner, String type, UUID opportunity, String status) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO ai_conversations (id, company_id, opportunity_id, owner_user_id, conversation_status,
				                              started_at, conversation_type)
				VALUES (?, ?, ?, ?, ?, now(), ?)
				""", id, company, opportunity, owner, status, type);
		return id;
	}

	private UUID insertMessage(UUID conversation, long sequence, String role, UUID clientMessageId, UUID analysis,
		UUID opportunityRevision, UUID profileRevision) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO ai_messages (id, ai_conversation_id, opportunity_revision_id, company_profile_revision_id,
				                         analysis_id, message_sequence, message_role, message_type, body_text,
				                         generation_status, client_message_id)
				VALUES (?, ?, ?, ?, ?, ?, ?, 'CHAT', '', 'STREAMING', ?)
				""", id, conversation, opportunityRevision, profileRevision, analysis, sequence, role, clientMessageId);
		return id;
	}

	private UUID insertProfileRevision(UUID conversation, int revisionNo) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_profile_revisions (id, company_id, revision_no, schema_version, profile_status,
				                                       profile_hash, features_json, frozen_inputs_json,
				                                       generation_policy_version, basis_at, change_reason, data_basis)
				SELECT ?, company_id, ?, '1', 'DRAFT', 'hash', '{"schema_version":1,"collection_state":"COMPLETE"}'::jsonb,
				       '{}'::jsonb, 'v1', now(), '테스트', 'PUBLIC_ONLY'
				FROM ai_conversations WHERE id = ?
				""", id, revisionNo, conversation);
		return id;
	}

	private void insertCitation(UUID message, int order, UUID evidenceSpan) {
		jdbc.update("""
				INSERT INTO ai_message_evidence_links (ai_message_id, evidence_span_id, citation_order)
				VALUES (?, ?, ?)
				""", message, evidenceSpan, order);
	}

	private static void assertRejected(Runnable statement, String constraintName) {
		assertThatThrownBy(statement::run)
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining(constraintName);
	}
}
