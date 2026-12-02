package a509.sai42.company.abandonment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.analysis.invalidation.service.CompanyAnalysisInvalidationGateway;
import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.security.DevAuthenticationFilter;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.api.CompanyProfileQueryService;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.notice.retention.CompanyNoticeDataCleanup;
import a509.sai42.support.IntegrationTest;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;

/**
 * 마지막 연결 회원이 떠난 기업의 자료 정리(ERD 156). PostgreSQL과 실제 `analysis` 무효화 연결부를 함께 검증한다.
 */
@IntegrationTest
@AutoConfigureMockMvc
@TestPropertySource(properties = {"sai42.analysis.company-invalidation-gateway.enabled=true", "sai42.analysis.invalidation-required=true"})
class CompanyAbandonmentCleanupTest {

	private static final UUID TEST_FIELD = UUID.fromString("00000000-0000-4000-8000-0000000000f1");

	@Autowired
	CompanyAbandonmentCleanupJob job;

	@Autowired
	MembershipCommandService membershipCommands;

	@Autowired
	CompanyRepository companies;

	@Autowired
	UserRepository users;

	@Autowired
	MockMvc mockMvc;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate transactions;

	@MockitoSpyBean
	CompanyAnalysisInvalidationGateway gateway;

	@MockitoSpyBean
	FileStorage fileStorage;

	@MockitoSpyBean
	CompanyNoticeDataCleanup notices;

	@Autowired
	CompanyProfileQueryService profiles;

	@Autowired
	ProfileFinalizer finalizer;

	@Autowired
	CompanyAbandonmentCleanup abandonmentCleanup;

	private UUID companyId;
	private UUID formerId;
	private UUID documentId;
	private UUID itemId;

	@BeforeEach
	void setUp() {
		// 다른 테스트가 남긴 기한 지난 대기 건이 이번 작업에 끼지 않게 미룬다
		jdbc.update("""
			UPDATE company_abandonment_cleanups SET next_attempt_at = now() + interval '1 day'
			WHERE cleanup_status = 'PENDING'
			""");
		companyId = createCompany();
		formerId = createUser("떠난 회원");
		// 떠난 회원이 남긴 자료: 문서(저장 파일), 보완값, 관심 분야, 자동 수집 제외
		documentId = insertDocument(formerId);
		itemId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, item_id, item_version, item_status)
			VALUES (?, ?, ?, 'licenses', '{"name":"소프트웨어사업자"}'::jsonb, '{}'::jsonb, 'DIRECT_INPUT', 'UNVERIFIED',
			        now() - interval '40 days', ?, 1, 'ACTIVE')
			""", IdGenerator.newId(), companyId, formerId, itemId);
		jdbc.update("""
			INSERT INTO company_interest_fields (company_id, business_field_id, selected_at, selected_by_user_id)
			VALUES (?, ?, now() - interval '40 days', ?)
			""", companyId, TEST_FIELD, formerId);
		jdbc.update("""
			INSERT INTO company_profile_exclusions (id, company_id, target_type, target_key, excluded_by_user_id,
			    excluded_at)
			VALUES (?, ?, 'PATENT', 'patent-1', ?, now() - interval '40 days')
			""", IdGenerator.newId(), companyId, formerId);
	}

	@Test
	void 보관_기간_전에는_정리하지_않는다() {
		UUID cleanup = insertPending(29);

		job.runOnce();

		assertThat(cleanupStatus(cleanup)).isEqualTo("PENDING");
		assertThat(documentStatus()).isEqualTo("PROCESSED");
	}

	@Test
	void 보관_기간이_지나면_회원_작성_자료를_한_번에_정리하고_기업_행은_남긴다() {
		UUID cleanup = insertPending(31);

		job.runOnce();

		assertThat(cleanupStatus(cleanup)).isEqualTo("DONE");
		assertThat(jdbc.queryForMap("""
			SELECT document_status, deletion_reason, deleted_by_user_id FROM company_documents WHERE id = ?
			""", documentId)).containsEntry("document_status", "DELETED")
			.containsEntry("deletion_reason", "COMPANY_ABANDONED").containsEntry("deleted_by_user_id", null);
		assertThat(latestItemStatus()).isEqualTo("DELETED");
		assertThat(count("company_interest_fields")).isZero();
		assertThat(count("company_profile_exclusions")).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM companies WHERE id = ?", Long.class, companyId))
			.isEqualTo(1L);
		// 기업 단위로 먼저, 이어서 문서·항목마다 무효화했고 공고 자료도 정리했다
		assertCompanyInvalidatedFirst();
		assertThat(invalidatedReasons()).containsExactlyInAnyOrder("COMPANY_ABANDONED", "COMPANY_EVIDENCE_DELETED",
			"COMPANY_PROFILE_ITEM_DELETED");
		verify(notices).purgeCompany(companyId);
	}

	@Test
	void 정리하면_회원_입력_내용과_지난_확정본을_비우고_공공_원본과_다른_기업과_이번_재확정본은_남긴다() {
		UUID supplement = jdbc.queryForObject("SELECT id FROM user_supplements WHERE item_id = ?", UUID.class, itemId);
		UUID[] review = insertReviewedCandidate();
		UUID sharedRevision = insertRevision("COMPANY_SHARED");
		UUID publicRevision = insertRevision("PUBLIC_ONLY");
		UUID evidence = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_evidence (id, company_id, user_supplement_id, evidence_type, title, summary_text,
			    structured_value_json, verification_status, content_hash, availability_status)
			VALUES (?, ?, ?, 'WORKFORCE', '보유 면허', '소프트웨어사업자', '{"value":"소프트웨어사업자"}', 'UNVERIFIED',
			        'evidence-hash', 'AVAILABLE')
			""", evidence, companyId, supplement);
		UUID revisionEvidence = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_profile_revision_evidence (id, company_profile_revision_id, company_evidence_id,
			    evidence_role, included_reason, evidence_hash)
			VALUES (?, ?, ?, 'GENERAL', '회원 입력', 'evidence-hash')
			""", revisionEvidence, sharedRevision, evidence);
		UUID sharedValue = insertResolvedValue("COMPANY_SHARED");
		UUID publicValue = insertResolvedValue("PUBLIC_ONLY");
		jdbc.update("""
			INSERT INTO resolved_profile_value_sources (id, resolved_profile_value_id, user_supplement_id, input_role,
			    source_order)
			VALUES (?, ?, ?, 'PRIMARY', 0)
			""", IdGenerator.newId(), sharedValue, supplement);
		UUID otherCompany = createCompany();
		UUID otherSupplement = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, item_id, item_version, item_status)
			VALUES (?, ?, ?, 'licenses', '{"name":"정보통신공사업"}'::jsonb, '{}'::jsonb, 'DIRECT_INPUT', 'UNVERIFIED',
			        now(), ?, 1, 'ACTIVE')
			""", otherSupplement, otherCompany, formerId, IdGenerator.newId());
		UUID conversation = insertConversation(companyId);
		UUID otherConversation = insertConversation(createCompany());
		UUID memberReviewed = insertWorkplaceCandidate("user", formerId);
		UUID systemApproved = insertWorkplaceCandidate("system:nps-match-v1", null);
		UUID cleanup = insertPending(31);

		job.runOnce();

		assertThat(cleanupStatus(cleanup)).isEqualTo("DONE");
		// 그 기업의 AI 대화는 본문을 비우고 닫는다(AI 파기). 다른 기업 대화는 그대로
		assertThat(conversationPurged(conversation)).isTrue();
		assertThat(conversationPurged(otherConversation)).isFalse();
		// 회원이 확인한 사업장 후보는 미확인으로, 시스템 자동 판단은 그대로
		assertThat(jdbc.queryForMap("""
			SELECT review_status, reviewed_by_ref, reviewed_by_user_id, reviewed_at, decision_reason
			FROM company_match_candidates WHERE id = ?
			""", memberReviewed)).containsEntry("review_status", "UNREVIEWED").containsEntry("reviewed_by_ref", null)
			.containsEntry("reviewed_by_user_id", null).containsEntry("reviewed_at", null)
			.containsEntry("decision_reason", null);
		assertThat(jdbc.queryForObject("SELECT review_status FROM company_match_candidates WHERE id = ?", String.class,
			systemApproved)).isEqualTo("APPROVED");
		String purged = "{\"valueStatus\": \"PURGED\"}";
		assertThat(jdbc.queryForMap("SELECT original_name, display_name FROM company_documents WHERE id = ?", documentId))
			.containsEntry("original_name", "삭제된 문서").containsEntry("display_name", null);
		assertThat(jdbc.queryForMap("""
			SELECT proposed_value_json, raw_text, location_json FROM company_document_extracted_values WHERE id = ?
			""", review[0])).containsEntry("proposed_value_json", null).containsEntry("raw_text", null)
			.containsEntry("location_json", null);
		assertThat(jdbc.queryForMap("""
			SELECT review_reason, final_value_json::text AS final_value FROM company_document_value_reviews WHERE id = ?
			""", review[1])).containsEntry("review_reason", null).containsEntry("final_value", purged);
		// 지운 버전까지 모든 버전의 값이 빈다
		assertThat(jdbc.queryForList("""
			SELECT DISTINCT value_json::text FROM user_supplements WHERE company_id = ?
			""", String.class, companyId)).containsExactly(purged);
		assertThat(jdbc.queryForMap("""
			SELECT title, summary_text, structured_value_json::text AS structured, content_hash
			FROM company_evidence WHERE id = ?
			""", evidence)).containsEntry("title", "삭제된 근거").containsEntry("summary_text", null)
			.containsEntry("structured", "{}").containsEntry("content_hash", "PURGED");
		assertThat(jdbc.queryForMap("""
			SELECT canonical_text, included_reason, evidence_hash FROM company_profile_revision_evidence WHERE id = ?
			""", revisionEvidence)).containsEntry("canonical_text", null).containsEntry("included_reason", "PURGED")
			.containsEntry("evidence_hash", "PURGED");
		assertThat(valueHash(sharedValue)).isEqualTo("PURGED");
		assertThat(valueHash(publicValue)).isEqualTo("value-hash");
		assertThat(jdbc.queryForMap("""
			SELECT frozen_inputs_json::text AS frozen, features_json::text AS features, profile_hash,
			       content_purged_at IS NOT NULL AS purged
			FROM company_profile_revisions WHERE id = ?
			""", sharedRevision)).containsEntry("frozen", "{}")
			.containsEntry("features", "{\"schema_version\": 1, \"collection_state\": {\"NTS\": \"SUCCEEDED\"}}")
			.containsEntry("profile_hash", "PURGED").containsEntry("purged", true);
		// 지난 공개 확정본도 옛 공공 값이라 비운다
		assertThat(jdbc.queryForObject("""
			SELECT profile_hash = 'PURGED' AND content_purged_at IS NOT NULL FROM company_profile_revisions WHERE id = ?
			""", Boolean.class, publicRevision)).isTrue();
		// 이번 정리의 재확정본(공개)은 비우지 않는다
		assertThat(jdbc.queryForObject("""
			SELECT count(*) FROM company_profile_revisions
			WHERE company_id = ? AND change_reason = 'COMPANY_ABANDONED' AND content_purged_at IS NULL
			""", Long.class, companyId)).isPositive();
		assertThat(profiles.findProfile(companyId, DataBasis.COMPANY_SHARED, sharedRevision)).isEmpty();
		assertThat(jdbc.queryForObject("SELECT value_json::text FROM user_supplements WHERE id = ?", String.class,
			otherSupplement)).isEqualTo("{\"name\": \"정보통신공사업\"}");
		// 원본 파일은 커밋 뒤 지우고, 실패하면 정리 작업이 다시 지운다(저장됨으로 남지 않는다)
		assertThat(jdbc.queryForObject("""
			SELECT f.storage_status FROM company_documents d JOIN company_file_objects f ON f.id = d.company_file_object_id
			WHERE d.id = ?
			""", String.class, documentId)).isNotEqualTo("STORED");
	}

	@Test
	void 정리하면_옛_공공_자료를_프로필에_쓰지_않고_다시_가입하면_새로_수집한다() {
		insertCompanyNameObservation("옛 회사명", "0 seconds");
		assertThat(finalizer.currentPublicValue(companyId, ProfileFields.COMPANY_NAME, "{}")).isPresent();
		insertPending(31);

		job.runOnce();

		assertThat(jdbc.queryForObject("SELECT public_data_reset_at IS NOT NULL FROM companies WHERE id = ?",
			Boolean.class, companyId)).isTrue();
		assertThat(finalizer.currentPublicValue(companyId, ProfileFields.COMPANY_NAME, "{}")).isEmpty();
		assertThat(syncJobsAfterReset()).isZero();

		confirmFirstAdmin(createUser("새 관리자"));

		assertThat(syncJobsAfterReset()).isPositive();
		// 정리 전에 요청한 수집이 정리 뒤에 저장한 관측(늦은 응답)은 쓰지 않는다
		insertCompanyNameObservation("늦게 온 옛 회사명", "1 day");
		assertThat(finalizer.currentPublicValue(companyId, ProfileFields.COMPANY_NAME, "{}")).isEmpty();
		// 기준 시각 뒤에 요청한 수집의 관측만 쓴다(DB·앱 시계 차이를 피해 1분 뒤 요청으로 둔다)
		insertCompanyNameObservation("새 회사명", "-1 minute");
		assertThat(finalizer.currentPublicValue(companyId, ProfileFields.COMPANY_NAME, "{}"))
			.map(ProfileFinalizer.PublicValue::valueJson).contains("\"새 회사명\"");
	}

	@Test
	void 실제_무효화_이후_정리에_실패하면_전부_되돌리고_다음_주기에_다시_한다() {
		UUID conversation = insertConversation(companyId);
		UUID cleanup = insertPending(31);
		failAfterInvalidation();

		job.runOnce();

		assertThat(jdbc.queryForMap("""
			SELECT cleanup_status, attempt_count, last_error, next_attempt_at > now() AS later
			FROM company_abandonment_cleanups WHERE id = ?
			""", cleanup)).containsEntry("cleanup_status", "PENDING").containsEntry("attempt_count", 1)
			.containsEntry("later", true);
		assertThat(count("analysis_invalidations")).isZero();
		assertThat(documentStatus()).isEqualTo("PROCESSED");
		assertThat(latestItemStatus()).isEqualTo("ACTIVE");
		assertThat(count("company_interest_fields")).isEqualTo(1L);
		assertThat(jdbc.queryForObject("SELECT original_name FROM company_documents WHERE id = ?", String.class,
			documentId)).isEqualTo("실적.pdf");
		assertThat(conversationPurged(conversation)).isFalse();
		CompanyNoticeDataCleanup target = org.springframework.test.util.AopTestUtils.getUltimateTargetObject(notices);
		org.mockito.Mockito.reset(target);
		jdbc.update("UPDATE company_abandonment_cleanups SET next_attempt_at = now() - interval '1 second' WHERE id = ?",
			cleanup);
		job.runOnce();

		assertThat(cleanupStatus(cleanup)).isEqualTo("DONE");
		assertThat(documentStatus()).isEqualTo("DELETED");
		// 두 번 모두 같은 무효화 요청(ID = 정리 대기 건, 발생 시각 = 정리 기한)이라 `analysis` 모듈이 같은 요청으로 본다
		Instant deadline = jdbc.queryForObject("SELECT last_left_at FROM company_abandonment_cleanups WHERE id = ?",
			java.sql.Timestamp.class, cleanup).toInstant().plus(java.time.Duration.ofDays(30));
		assertThat(invalidations().stream().filter(request -> request.reason().equals("COMPANY_ABANDONED")))
			.hasSize(2).allSatisfy(request -> {
				assertThat(request.invalidationId()).isEqualTo(cleanup);
				assertThat(request.occurredAt()).isEqualTo(deadline);
			});
	}

	@Test
	void 보관_기간_안에_새_관리자가_생기면_정리를_취소하고_자료를_남긴다() {
		UUID cleanup = insertPending(10);

		confirmFirstAdmin(createUser("새 관리자"));

		assertThat(cleanupStatus(cleanup)).isEqualTo("CANCELLED");
		assertThat(documentStatus()).isEqualTo("PROCESSED");
		assertThat(latestItemStatus()).isEqualTo("ACTIVE");
		// 정리하지 않으니 분석도 무효화하지 않는다
		verify(gateway, never()).invalidate(any());
	}

	@Test
	void 정리가_끝났거나_보관_기간이_지난_기업은_새로_시작한다() {
		insertPending(31);
		assertThat(abandonmentCleanup.isFreshStart(companyId, Instant.now())).isTrue();

		job.runOnce();

		assertThat(abandonmentCleanup.isFreshStart(companyId, Instant.now())).isTrue();
	}

	@Test
	void 보관_기간_안이거나_정리_기록이_없으면_기존_기업이다() {
		assertThat(abandonmentCleanup.isFreshStart(companyId, Instant.now())).isFalse();

		insertPending(29);

		assertThat(abandonmentCleanup.isFreshStart(companyId, Instant.now())).isFalse();
	}

	@Test
	void 지금_연결된_사람이_있으면_정리가_끝났어도_새로_시작하지_않는다() {
		insertPending(31);
		job.runOnce();
		jdbc.update("""
			INSERT INTO company_members(id,user_id,company_id,company_role,connection_status)
			VALUES(?,?,?,'ADMIN_CANDIDATE','AFFILIATION_IN_PROGRESS')
			""", IdGenerator.newId(), createUser("관리자 후보"), companyId);

		assertThat(abandonmentCleanup.isFreshStart(companyId, Instant.now())).isFalse();
	}

	@Test
	void 가입_전_정리는_보관_기간이_지난_것만_끝내고_기간_안이면_그대로_둔다() {
		UUID within = insertPending(29);

		assertThat(finishIfDue()).isFalse();
		assertThat(cleanupStatus(within)).isEqualTo("PENDING");
		assertThat(documentStatus()).isEqualTo("PROCESSED");

		jdbc.update("UPDATE company_abandonment_cleanups SET last_left_at = now() - interval '31 days' WHERE id = ?",
			within);

		assertThat(finishIfDue()).isTrue();
		assertThat(cleanupStatus(within)).isEqualTo("DONE");
		assertThat(count("company_interest_fields")).isZero();
		assertThat(finishIfDue()).isFalse();
	}

	@Test
	void 보관_기간이_지난_뒤_새_관리자는_연결되자마자_옛_자료를_볼_수_없다() throws Exception {
		UUID cleanup = insertPending(31);
		UUID admin = createUser("새 관리자");

		confirmFirstAdmin(admin);

		assertThat(cleanupStatus(cleanup)).isEqualTo("DONE");
		assertCompanyInvalidatedFirst();
		mockMvc.perform(get("/api/v1/companies/{companyId}/documents", companyId)
				.header(DevAuthenticationFilter.HEADER, admin.toString()))
			.andExpect(status().isOk()).andExpect(jsonPath("$.data.items").isEmpty());
		assertThat(latestItemStatus()).isEqualTo("DELETED");
		assertThat(count("company_interest_fields")).isZero();
		// 연결 회원용 프로필을 새 관리자 기준으로 다시 확정했다(옛 보완값 없음)
		assertThat(jdbc.queryForMap("""
			SELECT change_reason FROM company_profile_revisions
			WHERE company_id = ? AND data_basis = 'COMPANY_SHARED' ORDER BY revision_no DESC LIMIT 1
			""", companyId)).containsEntry("change_reason", "COMPANY_ABANDONED");
		assertThat(jdbc.queryForObject("""
			SELECT max(p.revision_no) > max(i.abandoned_profile_revision_no)
			FROM company_profile_revisions p JOIN analysis_invalidations i ON i.company_id = p.company_id
			WHERE p.company_id = ? AND p.data_basis = 'COMPANY_SHARED' AND i.reason = 'COMPANY_ABANDONED'
			""", Boolean.class, companyId)).isTrue();
		assertThat(jdbc.queryForList("""
			SELECT invalidated_analysis_count FROM analysis_invalidations
			WHERE company_id = ? AND target_type <> 'COMPANY'
			""", Integer.class, companyId)).containsExactly(0, 0);
		// 원본 파일은 커밋 뒤 지우고, AI 색인은 등록 전이라 바로 DELETED
		assertThat(jdbc.queryForObject("""
			SELECT f.storage_status FROM company_file_objects f JOIN company_documents d ON d.company_file_object_id = f.id
			WHERE d.id = ?
			""", String.class, documentId)).isIn("DELETE_PENDING", "DELETED");
	}

	@Test
	void 정리가_실패하면_새_관리자도_연결되지_않고_아무것도_바뀌지_않는다() {
		UUID cleanup = insertPending(31);
		UUID admin = createUser("새 관리자");
		failAfterInvalidation();

		assertThatThrownBy(() -> confirmFirstAdmin(admin)).isInstanceOf(RuntimeException.class);

		assertThat(cleanupStatus(cleanup)).isEqualTo("PENDING");
		assertThat(documentStatus()).isEqualTo("PROCESSED");
		assertThat(count("analysis_invalidations")).isZero();
		assertThat(jdbc.queryForObject("SELECT count(*) FROM company_members WHERE user_id = ?", Long.class, admin))
			.isZero();
	}

	@Test
	void 정리_실호출이_게시와_보관물을_차단하고_실패하면_함께_복구한다() {
		var fixture=new a509.sai42.support.PublicationRegressionFixture(jdbc,transactions);
		UUID parent=fixture.revision(null),unit=fixture.revision(parent),artifactUnit=fixture.revision(parent);
		UUID shared=fixture.profile(companyId,"COMPANY_SHARED"), publicProfile=fixture.profile(companyId,"PUBLIC_ONLY");
		UUID viewer=createUser("공개 후보"), other=fixture.company();
		jdbc.update("""
			INSERT INTO company_members(id,user_id,company_id,company_role,connection_status)
			VALUES(?,?,?,'ADMIN_CANDIDATE','AFFILIATION_IN_PROGRESS')
			""",IdGenerator.newId(),viewer,companyId);
		UUID published=fixture.publish(shared,"COMPANY_SHARED",unit);
		UUID publicAnalysis=fixture.publish(publicProfile,"PUBLIC_ONLY",unit);
		UUID otherAnalysis=fixture.publish(fixture.profile(other,"COMPANY_SHARED"),"COMPANY_SHARED",unit);
		UUID message=fixture.message(formerId,published);
		UUID request=fixture.artifact(fixture.running(shared,"COMPANY_SHARED",artifactUnit),shared);
		UUID publicRequest=fixture.artifact(fixture.running(publicProfile,"PUBLIC_ONLY",artifactUnit),publicProfile);
		UUID cleanup=insertPending(31),admin=createUser("새 관리자");
		var cleanupPort=org.springframework.test.util.AopTestUtils.<CompanyNoticeDataCleanup>getUltimateTargetObject(notices);
		org.mockito.Mockito.doAnswer(call -> {
			assertThat(fixture.status(published)).isEqualTo("BLOCKED");
			assertThat(fixture.purged(request)).isTrue();
			throw new IllegalStateException("Failure after invalidation");
		}).doCallRealMethod().when(cleanupPort).purgeCompany(companyId);

		assertThatThrownBy(() -> confirmFirstAdmin(admin)).isInstanceOf(IllegalStateException.class);
		assertThat(fixture.status(published)).isEqualTo("VISIBLE");
		assertThat(fixture.purged(request)).isFalse();
		// 공개 분석도 같은 트랜잭션에서 바뀌므로 실패하면 함께 되돌아온다
		assertThat(fixture.status(publicAnalysis)).isEqualTo("VISIBLE");
		assertThat(fixture.purged(publicRequest)).isFalse();
		assertThat(fixture.referencedAnalysis(message)).isEqualTo(published);
		confirmFirstAdmin(admin);

		assertThat(cleanupStatus(cleanup)).isEqualTo("DONE");
		assertThat(fixture.status(published)).isEqualTo("BLOCKED");
		assertThat(fixture.purged(request)).isTrue();
		assertThat(fixture.status(publicAnalysis)).as("정리는 공개 분석도 내린다").isEqualTo("BLOCKED");
		assertThat(fixture.purged(publicRequest)).as("공개 원장도 파기한다").isTrue();
		assertThat(fixture.status(otherAnalysis)).isEqualTo("VISIBLE");
		// 정리가 끝나면 AI 대화 파기가 메시지의 분석 참조를 비운다(실패 때는 위처럼 그대로)
		assertThat(fixture.referencedAnalysis(message)).isNull();
	}

	private void failAfterInvalidation() {
		org.mockito.Mockito.doAnswer(call -> {
			assertThat(count("analysis_invalidations")).isEqualTo(3L);
			throw new IllegalStateException("Cleanup failure after analysis invalidation");
		}).when(org.springframework.test.util.AopTestUtils.<CompanyNoticeDataCleanup>getUltimateTargetObject(notices)).purgeCompany(companyId);
	}

	private boolean finishIfDue() {
		return Boolean.TRUE.equals(transactions.execute(tx -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			return abandonmentCleanup.finishIfDue(companyId, Instant.now());
		}));
	}

	private void confirmFirstAdmin(UUID userId) {
		transactions.executeWithoutResult(tx -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			membershipCommands.confirmFirstAdmin(userId, companyId, Instant.now());
		});
	}

	private List<String> invalidatedReasons() {
		return invalidations().stream().map(AnalysisInvalidation::reason).toList();
	}

	// 이 기업의 첫 무효화는 기업 단위(사유 COMPANY_ABANDONED, 대상 COMPANY = 기업 ID)
	private void assertCompanyInvalidatedFirst() {
		AnalysisInvalidation first = invalidations().getFirst();
		assertThat(first.reason()).isEqualTo("COMPANY_ABANDONED");
		assertThat(first.target()).isEqualTo(new AnalysisInvalidation.Target("COMPANY", companyId.toString()));
	}

	private List<AnalysisInvalidation> invalidations() {
		ArgumentCaptor<AnalysisInvalidation> captor =
			ArgumentCaptor.forClass(AnalysisInvalidation.class);
		verify(gateway, atLeastOnce()).invalidate(captor.capture());
		return captor.getAllValues().stream().filter(request -> request.companyId().equals(companyId)).toList();
	}

	private UUID insertPending(int daysAgo) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_abandonment_cleanups (id, company_id, last_left_at, cleanup_status)
			VALUES (?, ?, now() - make_interval(days => ?), 'PENDING')
			""", id, companyId, daysAgo);
		return id;
	}

	private String cleanupStatus(UUID cleanup) {
		return jdbc.queryForObject("SELECT cleanup_status FROM company_abandonment_cleanups WHERE id = ?", String.class,
			cleanup);
	}

	private String documentStatus() {
		return jdbc.queryForObject("SELECT document_status FROM company_documents WHERE id = ?", String.class,
			documentId);
	}

	private String latestItemStatus() {
		return jdbc.queryForObject("""
			SELECT item_status FROM user_supplements WHERE item_id = ? ORDER BY item_version DESC LIMIT 1
			""", String.class, itemId);
	}

	private long count(String table) {
		return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE company_id = ?", Long.class, companyId);
	}

	// 문서 추출 후보와 그 확인 기록. [후보 ID, 확인 ID]
	private UUID[] insertReviewedCandidate() {
		UUID run = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no, content_version,
			    file_hash, extraction_version, item_count)
			VALUES (?, ?, 'SUCCEEDED', 1, 1, 'hash', 1, 1)
			""", run, documentId);
		UUID value = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extracted_values (id, company_document_extraction_run_id, field_code, item_order,
			    proposal_status, candidate_id, proposed_value_json, raw_text, location_json)
			VALUES (?, ?, 'licenses', 0, 'PROPOSED', 'c1', '{"name":"소프트웨어사업자"}', '소프트웨어사업자 신고',
			        '{"page":1}')
			""", value, run);
		UUID review = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_value_reviews (id, company_document_extracted_value_id, reviewer_user_id,
			    review_result, final_value_json, review_reason, reviewed_at)
			VALUES (?, ?, ?, 'ACCEPT', '{"name":"소프트웨어사업자"}', '서류와 같음', now())
			""", review, value, formerId);
		return new UUID[] {value, review};
	}

	private UUID insertRevision(String dataBasis) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_profile_revisions (id, company_id, revision_no, schema_version, profile_status,
			    profile_hash, features_json, frozen_inputs_json, generation_policy_version, basis_at, change_reason,
			    data_basis, finalized_at)
			VALUES (?, ?, (SELECT COALESCE(MAX(revision_no), 0) + 1 FROM company_profile_revisions WHERE company_id = ?),
			        '1', 'FINALIZED', 'old-hash',
			        '{"schema_version":1,"collection_state":{"NTS":"SUCCEEDED"},"items":[{"value":"소프트웨어사업자"}]}',
			        '{"memberProjects":["옛 실적"]}', 'v1', now() - interval '40 days', 'TEST', ?, now() - interval '40 days')
			""", id, companyId, companyId, dataBasis);
		return id;
	}

	private UUID insertResolvedValue(String dataBasis) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO resolved_profile_values (id, company_id, field_code, value_json, scope_json, resolution_method,
			    resolution_policy_version, normalization_version, resolution_reason, resolution_status, value_hash,
			    data_basis)
			VALUES (?, ?, 'licenses', '{"name":"소프트웨어사업자"}', '{}', 'SINGLE_SOURCE', 'v1', 'v1', '단일 출처',
			        'RESOLVED', 'value-hash', ?)
			""", id, companyId, dataBasis);
		return id;
	}

	// 국민연금 사업장 후보(승인 상태). reviewer가 user면 회원 확인, system:...이면 자동 승인
	private UUID insertWorkplaceCandidate(String reviewer, UUID reviewerUserId) {
		UUID call = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
			    mapping_version, policy_version, request_params_json, request_scope_json, requested_at, call_status,
			    response_availability, response_metadata_json)
			VALUES (?, 'NPS', 'workplace', 'search', 'v1', 'v1', 'v1', 'v1', '{}', '{}', now(), 'IN_PROGRESS',
			        'NOT_STORED', '{}')
			""", call);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_match_candidates (id, api_call_id, company_id, source_system, candidate_type,
			    candidate_business_key, candidate_name, candidate_identifiers_json, match_basis_json, review_status,
			    reviewed_by_ref, reviewed_by_user_id, reviewed_at, decision_reason, record_locator, source_ref_json)
			VALUES (?, ?, ?, 'NPS', 'NPS_WORKPLACE', ?, '테스트 사업장', '{}', '{}', 'APPROVED', ?, ?, now(), '확인',
			        '/items/0', ?::jsonb)
			""", id, call, companyId, UUID.randomUUID().toString(), reviewer, reviewerUserId,
			"{\"schema_version\":1,\"api_call_id\":\"" + call
				+ "\",\"record_locator\":\"/items/0\",\"source_field_path\":\"/seq\"}");
		return id;
	}

	// 떠난 회원의 대화(제목 있음)
	private UUID insertConversation(UUID company) {
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO ai_conversations (id, company_id, owner_user_id, conversation_status, started_at,
			    conversation_type, title)
			VALUES (?, ?, ?, 'CLOSED', now() - interval '40 days', 'GENERAL', '지난 대화')
			""", id, company, formerId);
		return id;
	}

	private boolean conversationPurged(UUID conversation) {
		return jdbc.queryForObject("""
			SELECT content_purged_at IS NOT NULL AND title IS NULL FROM ai_conversations WHERE id = ?
			""", Boolean.class, conversation);
	}

	// 관측은 지금 저장하고, 그 관측을 만든 호출은 지금 - requestedAgo에 요청한 것으로 둔다
	private void insertCompanyNameObservation(String name, String requestedAgo) {
		UUID call = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO api_call (id, source_system, service_name, operation_name, schema_version, adapter_version,
			    mapping_version, policy_version, request_params_json, request_scope_json, requested_at, call_status,
			    response_availability, response_metadata_json)
			VALUES (?, 'FSC', 'GetCorpBasicInfoService_V2', 'getCorpOutline_V2', 'v1', 'v1', 'v1', 'v1', '{}', '{}',
			        clock_timestamp() - CAST(? AS interval), 'IN_PROGRESS', 'NOT_STORED', '{}')
			""", call, requestedAgo);
		jdbc.update("""
			INSERT INTO source_observations (id, company_id, api_call_id, field_code, value_json, observed_at, scope_json,
			    normalization_version, verification_status, value_status, observation_hash, record_locator,
			    source_ref_json, source_field_path)
			VALUES (?, ?, ?, 'companyName', to_jsonb(CAST(? AS text)), clock_timestamp(), '{}', 'v1', 'VERIFIED',
			        'PRESENT', 'hash', '/0', ?::jsonb, '/corpNm')
			""", IdGenerator.newId(), companyId, call, name,
			"{\"schema_version\":1,\"api_call_id\":\"" + call
				+ "\",\"record_locator\":\"/0\",\"source_field_path\":\"/corpNm\"}");
	}

	private long syncJobsAfterReset() {
		return jdbc.queryForObject("""
			SELECT count(*) FROM external_api_sync_jobs j
			JOIN company_source_connections sc ON sc.id = j.company_source_connection_id
			JOIN companies c ON c.id = sc.company_id
			WHERE c.id = ? AND j.requested_at >= c.public_data_reset_at
			""", Long.class, companyId);
	}

	private String valueHash(UUID resolvedValueId) {
		return jdbc.queryForObject("SELECT value_hash FROM resolved_profile_values WHERE id = ?", String.class,
			resolvedValueId);
	}

	private UUID insertDocument(UUID uploader) {
		String key = FileStorage.newKey(StorageArea.COMPANY_DOCUMENTS, "pdf");
		fileStorage.store(StorageArea.COMPANY_DOCUMENTS, key,
			new ByteArrayInputStream("%PDF-1.4 abandoned".getBytes(StandardCharsets.UTF_8)), "application/pdf");
		UUID file = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_file_objects (id, storage_uri, content_hash, hash_algorithm, byte_size, storage_status,
			    retention_policy_version, file_format)
			VALUES (?, ?, 'hash', 'SHA-256', 18, 'STORED', 'v1', 'PDF')
			""", file, StorageArea.COMPANY_DOCUMENTS.prefix() + "/" + key);
		UUID id = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, company_file_object_id, document_type,
			    original_name, uploaded_at, document_status)
			VALUES (?, ?, ?, ?, 'PROJECT_EVIDENCE', '실적.pdf', now() - interval '40 days', 'PROCESSED')
			""", id, companyId, uploader, file);
		return id;
	}

	private UUID createUser(String name) {
		return users.save(User.signUp("user-" + UUID.randomUUID() + "@sai42.co.kr", name, "{bcrypt}not-used",
			Instant.now())).getId();
	}

	private UUID createCompany() {
		String brn = String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L));
		transactions.executeWithoutResult(tx -> companies.insertIfAbsent(IdGenerator.newId(), brn, "테스트"));
		return companies.findByBusinessRegistrationNo(brn).orElseThrow().getId();
	}
}
