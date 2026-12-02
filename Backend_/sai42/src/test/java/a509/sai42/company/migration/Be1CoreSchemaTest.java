package a509.sai42.company.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.outbox.OutboxDelivery;
import a509.sai42.common.outbox.OutboxDispatcher;
import a509.sai42.common.outbox.OutboxMessage;
import a509.sai42.common.outbox.OutboxSupport;
import a509.sai42.support.IntegrationTest;

/**
 * 핵심 테이블의 DB 제약이 서비스 코드의 마지막 방어선으로 동작하는지 확인한다.
 * 상태 전이 검증 자체는 서비스 코드에서 한다(docs/backend/service-rules.md).
 */
@IntegrationTest
class Be1CoreSchemaTest {

	private static final UUID TEST_FIELD = UUID.fromString("00000000-0000-4000-8000-0000000000f1");

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	OutboxSupport outboxSupport;

	// users

	@Test
	void 탈퇴하지_않은_계정끼리는_이메일이_겹칠_수_없고_탈퇴_후에는_재가입할_수_있다() {
		String email = uniqueEmail();
		UUID first = insertUser(email);

		assertRejected(() -> insertUser(email), "uqx_users_active_email");

		jdbc.update("UPDATE users SET account_status = 'WITHDRAWN', withdrawn_at = now() WHERE id = ?", first);
		UUID rejoined = insertUser(email);
		assertThat(rejoined).isNotEqualTo(first);
	}

	@Test
	void 이메일은_소문자로_정규화돼야_하고_탈퇴_계정은_탈퇴_시각이_있어야_한다() {
		assertRejected(() -> insertUser("sample-248240e1@example.invalid"), "ck_users_email_normalized");
		UUID user = insertUser(uniqueEmail());
		assertRejected(() -> jdbc.update("UPDATE users SET account_status = 'WITHDRAWN' WHERE id = ?", user),
			"ck_users_withdrawn_at");
	}

	// companies

	@Test
	void 사업자번호는_숫자_10자리이고_기업마다_유일하다() {
		String brn = uniqueBrn();
		insertCompany(brn);

		assertRejected(() -> insertCompany(brn), "uq_companies_business_registration_no");
		assertRejected(() -> insertCompany("123-45-67890"), "ck_companies_brn_format");
	}

	// company_members

	@Test
	void 사용자는_활성_기업_연결을_하나만_가질_수_있다() {
		UUID user = insertUser(uniqueEmail());
		insertMember(user, insertCompany(uniqueBrn()), "MEMBER", "CONNECTED", null);

		assertRejected(() -> insertMember(user, insertCompany(uniqueBrn()), "ADMIN_CANDIDATE", "AFFILIATION_REQUIRED",
			null), "uqx_members_one_active");
	}

	@Test
	void 기업의_현재_관리자는_한_명이고_종료된_관리자는_세지_않는다() {
		UUID company = insertCompany(uniqueBrn());
		UUID firstAdmin = insertMember(insertUser(uniqueEmail()), company, "ADMIN", "CONNECTED", null);

		assertRejected(() -> insertMember(insertUser(uniqueEmail()), company, "ADMIN", "CONNECTED", null),
			"uqx_members_one_current_admin");

		jdbc.update("UPDATE company_members SET ended_at = GREATEST(now(), created_at), end_reason = 'ADMIN_TRANSFERRED' WHERE id = ?",
			firstAdmin);
		insertMember(insertUser(uniqueEmail()), company, "ADMIN", "CONNECTED", null);
	}

	@Test
	void 역할과_연결_상태는_서로_맞아야_한다() {
		UUID company = insertCompany(uniqueBrn());

		assertRejected(() -> insertMember(insertUser(uniqueEmail()), company, "NONE", "CONNECTED", null),
			"ck_members_connected_role");
		assertRejected(() -> insertMember(insertUser(uniqueEmail()), company, "MEMBER", "JOIN_APPROVAL_PENDING",
			null), "ck_members_role_connected");
		assertRejected(() -> insertMember(insertUser(uniqueEmail()), company, "MEMBER", "CONNECTED", "skip-joined-at"),
			"ck_members_connected_role");
		// 소속 확인이 반려돼도 관리자 후보 역할은 유지된다(API 4.1 규칙 2).
		insertMember(insertUser(uniqueEmail()), company, "ADMIN_CANDIDATE", "REJECTED", null);
	}

	// company_join_requests

	@Test
	void 같은_기업에_대기_중인_가입_요청은_하나뿐이다() {
		UUID user = insertUser(uniqueEmail());
		UUID company = insertCompany(uniqueBrn());
		UUID first = insertJoinRequest(user, company);

		assertRejected(() -> insertJoinRequest(user, company), "uqx_company_join_requests_pending");

		jdbc.update("""
				UPDATE company_join_requests
				SET request_status = 'CANCELLED', closed_at = now(), close_reason = 'REQUESTER_CANCELLED'
				WHERE id = ?
				""", first);
		insertJoinRequest(user, company);
	}

	@Test
	void 승인_반려에는_심사자가_취소에는_종료_사유가_필요하다() {
		UUID request = insertJoinRequest(insertUser(uniqueEmail()), insertCompany(uniqueBrn()));

		assertRejected(() -> jdbc.update("UPDATE company_join_requests SET request_status = 'APPROVED' WHERE id = ?",
			request), "ck_join_requests_reviewed");
		assertRejected(() -> jdbc.update("""
				UPDATE company_join_requests SET request_status = 'CANCELLED', closed_at = now(), close_reason = ' '
				WHERE id = ?
				""", request), "ck_join_requests_cancelled");
	}

	// company_affiliation_requests

	@Test
	void 진행_중인_소속_확인은_하나뿐이고_나라장터_홈페이지_출처를_허용한다() {
		UUID user = insertUser(uniqueEmail());
		UUID company = insertCompany(uniqueBrn());
		insertAffiliation(user, company, "G2B");

		assertRejected(() -> insertAffiliation(user, company, "FSC"), "uqx_affiliation_open");
		assertRejected(() -> insertAffiliation(insertUser(uniqueEmail()), company, "BLOG"),
			"ck_aff_req_homepage_source");
	}

	@Test
	void 종료_상태와_종료_시각은_함께_움직인다() {
		UUID request = insertAffiliation(insertUser(uniqueEmail()), insertCompany(uniqueBrn()), null);

		assertRejected(() -> jdbc.update("""
				UPDATE company_affiliation_requests SET status = 'SUPERSEDED', close_reason = 'OTHER_ADMIN_CONFIRMED'
				WHERE id = ?
				""", request), "ck_aff_req_closed");
		assertRejected(() -> jdbc.update(
			"UPDATE company_affiliation_requests SET status = 'OPERATOR_REVIEW_PENDING' WHERE id = ?", request),
			"ck_aff_req_submitted");
	}

	// company_outbox_events

	@Test
	void company_outbox는_producer_BE1만_받고_전달_완료에는_작업_ID가_필요하다() {
		UUID company = insertCompany(uniqueBrn());

		assertRejected(() -> insertOutbox(company, "BE2"), "ck_co_outbox_producer");
		UUID event = insertOutbox(company, "BE1");
		assertRejected(() -> jdbc.update("""
				UPDATE company_outbox_events SET delivery_status = 'DELIVERED', delivered_at = now() WHERE id = ?
				""", event), "ck_co_outbox_delivered");
		assertRejected(() -> jdbc.update("""
				UPDATE company_outbox_events SET delivery_status = 'DELIVERED', delivered_at = now(), disposition = 'CREATED'
				WHERE id = ?
				""", event), "ck_co_outbox_delivered");
	}

	@Test
	void 최신_상태로_대체되어_무시된_전달만_작업_ID가_없어도_된다() {
		UUID event = insertOutbox(insertCompany(uniqueBrn()), "BE1");

		assertThat(jdbc.update("""
			UPDATE company_outbox_events SET delivery_status = 'DELIVERED', delivered_at = now(),
			    disposition = 'STALE_IGNORED'
			WHERE id = ?
			""", event)).isEqualTo(1);
		// 접수 결과 객체도 같은 규칙이다
		assertThat(new OutboxDelivery(null, "STALE_IGNORED").analysisJobId()).isNull();
		assertThatThrownBy(() -> new OutboxDelivery(null, "CREATED")).isInstanceOf(NullPointerException.class);
		// OBSERVED(작업 없는 관측)는 공고 전용 트리거라 `company` outbox(138)에는 받지 않는다(공용 결과 객체만 허용)
		UUID observedRow = insertOutbox(insertCompany(uniqueBrn()), "BE1");
		assertRejected(() -> jdbc.update("""
				UPDATE company_outbox_events SET delivery_status = 'DELIVERED', delivered_at = now(), disposition = 'OBSERVED'
				WHERE id = ?
				""", observedRow), "ck_co_outbox_delivered");
	}

	@Test
	void 공통_발송기가_실제_company_outbox_테이블에서_전달을_완료한다() {
		UUID event = insertOutbox(insertCompany(uniqueBrn()), "BE1");
		UUID jobId = UUID.randomUUID();
		OutboxDispatcher dispatcher = new OutboxDispatcher(outboxSupport, "company_outbox_events") {
			@Override
			protected OutboxDelivery deliver(OutboxMessage message) {
				return new OutboxDelivery(jobId, "CREATED");
			}
		};

		while (dispatcher.dispatchBatch() > 0) {
			// 다른 테스트가 남긴 대기 행까지 모두 처리한다.
		}

		assertThat(jdbc.queryForObject("SELECT delivery_status FROM company_outbox_events WHERE id = ?", String.class,
			event)).isEqualTo("DELIVERED");
		assertThat(jdbc.queryForObject("SELECT analysis_job_id FROM company_outbox_events WHERE id = ?", UUID.class,
			event)).isEqualTo(jobId);
	}

	@Test
	void outbox의_공고는_있는_공고만_가리킨다() {
		UUID event = insertOutbox(insertCompany(uniqueBrn()), "BE1");
		UUID opportunity = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO opportunity (id, source_system, first_seen_at, last_seen_at, record_status, opportunity_kind,
				                         unit_type, source_record_key, source_unit_key)
				VALUES (?, 'G2B', now(), now(), 'ACTIVE', 'PROCUREMENT', 'ANNOUNCEMENT', ?, '')
				""", opportunity, opportunity.toString());
		String setOpportunity = "UPDATE company_outbox_events SET opportunity_id = ? WHERE id = ?";

		assertRejected(() -> jdbc.update(setOpportunity, UUID.randomUUID(), event), "fk_company_outbox_events_opportunity");
		assertThat(jdbc.update(setOpportunity, opportunity, event)).isEqualTo(1);
	}

	// user_notification_preferences

	@Test
	void 알림_설정은_30분_단위_시각과_0_30일과_서울_시간대만_받는다() {
		UUID user = insertUser(uniqueEmail());
		String insert = """
				INSERT INTO user_notification_preferences (user_id, morning_send_time, deadline_days_before, timezone_name)
				VALUES (?, ?::time, ?, ?)
				""";
		assertRejected(() -> jdbc.update(insert, user, "07:15", 3, "Asia/Seoul"),
			"ck_notification_preferences_send_time");
		assertRejected(() -> jdbc.update(insert, user, "05:30", 3, "Asia/Seoul"),
			"ck_notification_preferences_send_time");
		assertRejected(() -> jdbc.update(insert, user, "22:30", 3, "Asia/Seoul"),
			"ck_notification_preferences_send_time");
		assertRejected(() -> jdbc.update(insert, user, "09:00", 31, "Asia/Seoul"), "ck_notification_preferences_days");
		assertRejected(() -> jdbc.update(insert, user, "09:00", 3, "UTC"), "ck_notification_preferences_timezone");
		jdbc.update(insert, user, "22:00", 0, "Asia/Seoul");
		assertRejected(() -> jdbc.update(insert, user, "09:00", 3, "Asia/Seoul"), "pk_user_notification_preferences");
	}

	// operator_audit_logs

	@Test
	void 운영_감사_이력은_고치거나_지울_수_없다() {
		UUID operator = insertUser(uniqueEmail());
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO operator_audit_logs (id, operator_user_id, target_type, target_id, action_type, request_id)
				VALUES (?, ?, 'USER', ?, 'TEST_ACTION', 'req-test')
				""", id, operator, operator);

		assertRejected(() -> jdbc.update("UPDATE operator_audit_logs SET reason = '고침' WHERE id = ?", id),
			"append_only_violation");
		assertRejected(() -> jdbc.update("DELETE FROM operator_audit_logs WHERE id = ?", id), "append_only_violation");
		assertThat(jdbc.queryForObject("SELECT reason FROM operator_audit_logs WHERE id = ?", String.class, id))
			.isNull();
	}

	// policy_document_versions·user_consent_events

	@Test
	void 약관_본문_해시는_본문과_같아야_하고_게시한_버전은_은퇴_시각만_한_번_정할_수_있다() {
		String content = "# 테스트 약관\n본문 " + UUID.randomUUID();
		assertRejected(() -> insertPolicy(content, "0".repeat(64)), "ck_policy_content_hash");
		UUID policy = insertPolicy(content, null);

		assertRejected(() -> jdbc.update("UPDATE policy_document_versions SET content = content || '!' WHERE id = ?",
			policy), "policy_version_immutable");
		assertRejected(() -> jdbc.update("UPDATE policy_document_versions SET is_required = true WHERE id = ?",
			policy), "policy_version_immutable");
		assertRejected(() -> jdbc.update("DELETE FROM policy_document_versions WHERE id = ?", policy),
			"policy_version_immutable");
		assertRejected(() -> jdbc.update(
			"UPDATE policy_document_versions SET retired_at = effective_at - interval '1 day' WHERE id = ?", policy),
			"ck_policy_retired");

		jdbc.update("UPDATE policy_document_versions SET retired_at = effective_at + interval '1 day' WHERE id = ?",
			policy);
		assertRejected(() -> jdbc.update(
			"UPDATE policy_document_versions SET retired_at = effective_at + interval '2 days' WHERE id = ?", policy),
			"policy_version_immutable");
	}

	@Test
	void 동의_이력은_추가만_하고_사용자별_순번은_한_번뿐이며_요청_ID는_추적용이라_겹쳐도_된다() {
		UUID user = insertUser(uniqueEmail());
		UUID policy = insertPolicy("# 테스트 약관\n" + UUID.randomUUID(), null);
		String insert = """
				INSERT INTO user_consent_events (id, user_id, policy_document_version_id, decision, occurred_at, request_id,
				                                 event_sequence)
				VALUES (?, ?, ?, ?, now(), ?, ?)
				""";
		UUID event = IdGenerator.newId();
		jdbc.update(insert, event, user, policy, "AGREED", "req-1", 1);

		assertRejected(() -> jdbc.update(insert, IdGenerator.newId(), user, policy, "AGREED", "req-2", 1),
			"uq_consent_events_sequence");
		assertRejected(() -> jdbc.update(insert, IdGenerator.newId(), user, policy, "MAYBE", "req-3", 2),
			"ck_consent_decision");
		assertRejected(() -> jdbc.update(insert, IdGenerator.newId(), user, policy, "AGREED", "req-3", 0),
			"ck_consent_sequence");
		assertRejected(() -> jdbc.update("UPDATE user_consent_events SET decision = 'WITHDRAWN' WHERE id = ?", event),
			"append_only_violation");
		assertRejected(() -> jdbc.update("DELETE FROM user_consent_events WHERE id = ?", event),
			"append_only_violation");
		// 같은 요청 ID로 같은 버전의 철회도 남는다(요청 ID는 X-Request-Id, 추적용)
		jdbc.update(insert, IdGenerator.newId(), user, policy, "WITHDRAWN", "req-1", 2);
	}

	@Test
	void 알림_발송_기록은_같은_키를_한_번만_받고_종류_상태_선점_보낸_시각을_검사한다() {
		UUID user = insertUser(uniqueEmail());
		String insert = """
				INSERT INTO notification_deliveries (id, user_id, notification_type, scheduled_at, status, deduplication_key,
				                                     payload_json, lease_token, lease_expires_at, sent_at)
				VALUES (?, ?, ?, now(), ?, ?, CAST(? AS jsonb), ?, ?, ?)
				""";
		String key = "MORNING_DIGEST:" + user + ":2026-11-10";
		UUID delivery = IdGenerator.newId();
		jdbc.update(insert, delivery, user, "MORNING_DIGEST", "QUEUED", key, "{}", null, null, null);

		assertRejected(() -> jdbc.update(insert, IdGenerator.newId(), user, "MORNING_DIGEST", "QUEUED", key, "{}", null,
			null, null), "uq_notification_deliveries_dedup");
		assertRejected(() -> jdbc.update(insert, IdGenerator.newId(), user, "WEEKLY", "QUEUED", "k-type-" + user, "{}",
			null, null, null), "ck_notification_deliveries_type");
		assertRejected(() -> jdbc.update(insert, IdGenerator.newId(), user, "DEADLINE_ALERT", "DONE", "k-status-" + user,
			"{}", null, null, null), "ck_notification_deliveries_status");
		assertRejected(() -> jdbc.update(insert, IdGenerator.newId(), user, "DEADLINE_ALERT", "QUEUED", " ", "{}", null,
			null, null), "ck_notification_deliveries_dedup");
		assertRejected(() -> jdbc.update(insert, IdGenerator.newId(), user, "DEADLINE_ALERT", "QUEUED", "k-array-" + user,
			"[]", null, null, null), "ck_notification_deliveries_payload");
		assertRejected(() -> jdbc.update(insert, IdGenerator.newId(), user, "DEADLINE_ALERT", "SENDING", "k-lease-" + user,
			"{}", UUID.randomUUID(), null, null), "ck_notification_deliveries_lease");
		assertRejected(() -> jdbc.update("UPDATE notification_deliveries SET status = 'SENT' WHERE id = ?", delivery),
			"ck_notification_deliveries_sent");
		assertRejected(() -> jdbc.update("UPDATE notification_deliveries SET attempt_count = -1 WHERE id = ?", delivery),
			"ck_notification_deliveries_attempts");
		jdbc.update("UPDATE notification_deliveries SET status = 'SENT', sent_at = now() WHERE id = ?", delivery);
	}

	// 다른 테스트의 "지금 적용 중인 약관"에 섞이지 않게 먼 미래에 시작하는 알림 메일 문서로 만든다. hash가 null이면 본문으로 계산
	private UUID insertPolicy(String content, String hash) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO policy_document_versions (id, policy_type, version, title, content, content_hash, is_required,
				                                      effective_at)
				VALUES (?, 'EMAIL_NOTIFICATION', ?, '테스트 약관', ?,
				        COALESCE(?, encode(sha256(convert_to(?, 'UTF8')), 'hex')), false, '2999-01-01T00:00:00Z')
				""", id, "test-" + id, content, hash, content);
		return id;
	}

	// company_interest_fields·updated_at

	@Test
	void 세부_관심_분야는_같은_구분의_있는_그룹_아래에만_둔다() {
		// TEST_AI(f1)는 TECH 그룹, TEST_INDUSTRY(f5)는 INDUSTRY 그룹
		insertBusinessField("00000000-0000-4000-8000-0000000000f1", "TECH");

		assertRejected(() -> insertBusinessField("00000000-0000-4000-8000-0000000000f5", "TECH"),
			"fk_business_fields_parent");
		assertRejected(() -> insertBusinessField(UUID.randomUUID().toString(), "TECH"), "fk_business_fields_parent");
		assertRejected(() -> insertBusinessField(null, "OTHER"), "d_business_fields_field_kind");

		UUID self = IdGenerator.newId();
		assertRejected(() -> jdbc.update("""
				INSERT INTO business_fields (id, field_code, field_name, is_active, display_order, parent_field_id,
				                             field_kind)
				VALUES (?, ?, '자기 참조', true, 0, ?, 'TECH')
				""", self, "SELF_" + self, self), "ck_business_fields_parent_not_self");
	}

	@Test
	void 관심_분야는_등록된_코드만_고를_수_있고_수정하면_updated_at이_바뀐다() {
		UUID company = insertCompany(uniqueBrn());
		UUID selector = insertUser(uniqueEmail());
		jdbc.update("""
				INSERT INTO company_interest_fields (company_id, business_field_id, selected_by_user_id, selected_at)
				VALUES (?, ?, ?, now())
				""", company, TEST_FIELD, selector);

		assertRejected(() -> jdbc.update("""
				INSERT INTO company_interest_fields (company_id, business_field_id, selected_by_user_id, selected_at)
				VALUES (?, ?, ?, now())
				""", company, UUID.randomUUID(), selector), "fk_company_interest_fields_business_field");

		assertRejected(() -> jdbc.update("""
				INSERT INTO company_interest_fields (company_id, business_field_id, selected_at)
				VALUES (?, '00000000-0000-4000-8000-0000000000f2', now())
				""", company), "selected_by_user_id");
		assertRejected(() -> jdbc.update("""
				INSERT INTO company_interest_fields (company_id, business_field_id, selected_by_user_id, selected_at)
				VALUES (?, '00000000-0000-4000-8000-0000000000f2', ?, now())
				""", company, UUID.randomUUID()), "fk_company_interest_fields_selected_by");

		Instant before = jdbc.queryForObject("SELECT updated_at FROM companies WHERE id = ?", Instant.class, company);
		jdbc.update("UPDATE companies SET company_name_cache = '사이42' WHERE id = ?", company);
		Instant after = jdbc.queryForObject("SELECT updated_at FROM companies WHERE id = ?", Instant.class, company);
		assertThat(after).isAfter(before);
	}

	@Test
	void 회원_변경_이력은_종류별로_상대_연결과_사유_규칙을_지킨다() {
		UUID company = insertCompany(uniqueBrn());
		UUID admin = insertUser(uniqueEmail());
		UUID member = insertUser(uniqueEmail());
		UUID adminRow = insertMember(admin, company, "ADMIN", "CONNECTED", null);
		UUID memberRow = insertMember(member, company, "MEMBER", "CONNECTED", null);

		insertMemberEvent(company, "ADMIN_TRANSFERRED", memberRow, member, adminRow, admin, "담당자 변경");
		insertMemberEvent(company, "ADMIN_TRANSFERRED", memberRow, member, adminRow, admin, null);
		insertMemberEvent(company, "MEMBER_REMOVED", memberRow, member, null, admin, null);
		insertMemberEvent(company, "MEMBER_RESTORED", memberRow, member, memberRow, admin, null);

		assertRejected(() -> insertMemberEvent(company, "MEMBER_LEFT", memberRow, member, adminRow, admin, null),
			"ck_member_events_type");
		// 이전·되돌리기는 상대 연결이 필요하고 내보내기는 없다
		assertRejected(() -> insertMemberEvent(company, "MEMBER_RESTORED", memberRow, member, null, admin, null),
			"ck_member_events_related");
		assertRejected(() -> insertMemberEvent(company, "MEMBER_REMOVED", memberRow, member, adminRow, admin, null),
			"ck_member_events_related");
		// 사유는 관리자 이전에만, 공백 불가
		assertRejected(() -> insertMemberEvent(company, "MEMBER_REMOVED", memberRow, member, null, admin, "퇴사"),
			"ck_member_events_reason");
		assertRejected(() -> insertMemberEvent(company, "ADMIN_TRANSFERRED", memberRow, member, adminRow, admin, " "),
			"ck_member_events_reason");
	}

	private void insertMemberEvent(UUID company, String type, UUID memberRow, UUID user, UUID related, UUID actor,
		String reason) {
		jdbc.update("""
				INSERT INTO company_member_events (id, company_id, event_type, member_id, user_id, related_member_id,
				                                   actor_user_id, reason, occurred_at)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, now())
				""", IdGenerator.newId(), company, type, memberRow, user, related, actor, reason);
	}

	private UUID insertUser(String email) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
				                   account_status, email_verified_at)
				VALUES (?, ?, split_part(?, '@', 2), '테스트', '{bcrypt}hash', 'USER', 'ACTIVE', now())
				""", id, email, email);
		return id;
	}

	private UUID insertBusinessField(String parentId, String kind) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO business_fields (id, field_code, field_name, is_active, display_order, parent_field_id,
				                             field_kind)
				VALUES (?, ?, '테스트 세부', true, 0, CAST(? AS uuid), ?)
				""", id, "FIELD_" + id, parentId, kind);
		return id;
	}

	private UUID insertCompany(String brn) {
		UUID id = IdGenerator.newId();
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')",
			id, brn);
		return id;
	}

	private UUID insertMember(UUID user, UUID company, String role, String status, String skipJoinedAt) {
		UUID id = IdGenerator.newId();
		boolean joined = "CONNECTED".equals(status) && skipJoinedAt == null;
		jdbc.update("""
				INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at)
				VALUES (?, ?, ?, ?, ?, ?)
				""", id, user, company, role, status, joined ? Timestamp.from(Instant.now()) : null);
		return id;
	}

	private UUID insertJoinRequest(UUID user, UUID company) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_join_requests (id, requester_user_id, company_id, request_status, requested_at, source)
				VALUES (?, ?, ?, 'PENDING', now(), 'DIRECT')
				""", id, user, company);
		return id;
	}

	private UUID insertAffiliation(UUID user, UUID company, String homepageSource) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_affiliation_requests (id, company_id, requester_user_id, request_type, method, status,
				                                          homepage_source, verification_basis_json,
				                                          verification_policy_version, submitted_documents_json)
				VALUES (?, ?, ?, 'AFFILIATION', 'AUTO', 'DOCUMENTS_REQUIRED', ?, '{}'::jsonb, 'v1', '[]'::jsonb)
				""", id, company, user, homepageSource);
		return id;
	}

	private UUID insertOutbox(UUID company, String producer) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
				INSERT INTO company_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, company_id,
				                                   data_basis, trigger_type, change_type, payload_json, occurred_at)
				VALUES (?, ?, 'company.profile.changed.v1', 'COMPANY_PROFILE', ?, ?, 'PUBLIC_ONLY',
				        'COMPANY_PROFILE_CHANGED', 'ADDED', '{}'::jsonb, now())
				""", id, producer, company, company);
		return id;
	}

	private static String uniqueEmail() {
		return "user-" + UUID.randomUUID() + "@sai42.kr";
	}

	private static String uniqueBrn() {
		return String.format("%010d", Math.floorMod(UUID.randomUUID().getMostSignificantBits(), 10_000_000_000L));
	}

	private static void assertRejected(Runnable statement, String constraintName) {
		assertThatThrownBy(statement::run)
			.isInstanceOf(DataIntegrityViolationException.class)
			.hasMessageContaining(constraintName);
	}
}
