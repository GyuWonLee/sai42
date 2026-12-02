package a509.sai42.company.profile.supplement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.ProfileFields;
import a509.sai42.company.profile.ProfileChangeOutbox.Cause;
import a509.sai42.company.profile.ProfileFinalizer;
import a509.sai42.company.profile.supplement.DocumentReviewSupplements.Prepared;
import a509.sai42.support.IntegrationTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 문서 값 확인으로 만드는 보완값(050 DOCUMENT_REVIEW)과 근거 확인 재분석 요청(COMPANY_EVIDENCE_CONFIRMED).
 */
@IntegrationTest
class DocumentReviewSupplementsTest {

	@Autowired
	DocumentReviewSupplements supplements;

	@Autowired
	ProfileFinalizer finalizer;

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	JsonMapper jsonMapper;

	@Autowired
	TransactionTemplate transactions;

	private UUID companyId;
	private UUID userId;
	private UUID documentId;
	private int attempt;

	@BeforeEach
	void setUp() {
		companyId = IdGenerator.newId();
		jdbc.update("INSERT INTO companies (id, business_registration_no, company_status) VALUES (?, ?, 'ACTIVE')",
			companyId, String.valueOf(ThreadLocalRandom.current().nextLong(1_000_000_000L, 9_999_999_999L)));
		userId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
			                   account_status, email_verified_at)
			VALUES (?, ?, 'sai42.kr', '회원', '{bcrypt}hash', 'USER', 'ACTIVE', now())
			""", userId, "user-" + userId + "@sai42.kr");
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, joined_at, created_at)
			VALUES (?, ?, ?, 'MEMBER', 'CONNECTED', now(), now() - interval '1 hour')
			""", IdGenerator.newId(), userId, companyId);
		documentId = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name,
			                               uploaded_at, document_status, content_version)
			VALUES (?, ?, ?, 'CERTIFICATE', '인증서.pdf', now(), 'PROCESSED', 3)
			""", documentId, companyId, userId);
	}

	@Test
	void 문서_확인_값은_직접_입력과_같은_검사로_정리해_확인_기록과_연결해_저장한다() {
		Prepared certification = supplements.prepare(ProfileFields.CERTIFICATIONS,
			json("{\"certType\":\"ISO_9001\"}"), json("{\"name\":\"ISO 9001\",\"issuer\":\"한국인증원\","
				+ "\"validUntil\":\"2027-12-31\"}"));
		Prepared project = supplements.prepare(DocumentReviewSupplements.PROJECT, json("{}"),
			json("{\"title\":\"스마트시티 구축\",\"amount\":300000000,\"currency\":\"KRW\",\"contractDate\":\"2025-01-02\"}"));
		UUID review = insertReview();

		transactions.executeWithoutResult(status -> {
			supplements.insert(certification, companyId, userId, review, now());
			supplements.insert(project, companyId, userId, review, now());
		});

		Map<String, Object> saved = jdbc.queryForMap("""
			SELECT supplement_type, verification_status, company_document_value_review_id, item_version,
			       scope_json->>'itemKey' AS item_key, value_json->>'issuer' AS issuer
			FROM user_supplements WHERE item_id = ?
			""", certification.itemId());
		assertThat(saved).containsEntry("supplement_type", "DOCUMENT_REVIEW")
			.containsEntry("verification_status", "UNVERIFIED").containsEntry("company_document_value_review_id", review)
			.containsEntry("item_version", 1L).containsEntry("issuer", "한국인증원");
		// 번호 없는 인증은 서버가 항목 ID로 범위를 만든다
		assertThat(saved.get("item_key")).isEqualTo(certification.itemId().toString());
		// 직접 입력에 없는 키(계약일 등)도 그대로 보관한다
		assertThat(jdbc.queryForObject("SELECT value_json->>'contractDate' FROM user_supplements WHERE item_id = ?",
			String.class, project.itemId())).isEqualTo("2025-01-02");
	}

	@Test
	void 형식이_틀리면_6_11과_같은_422다() {
		assertThatThrownBy(() -> supplements.prepare(DocumentReviewSupplements.PROJECT, json("{}"),
			json("{\"amount\":-1}"))).isInstanceOfSatisfying(BusinessException.class,
			e -> assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.VALIDATION_ERROR));
		assertThatThrownBy(() -> supplements.prepare(ProfileFields.CERTIFICATIONS, json("{}"), json("{}")))
			.isInstanceOf(BusinessException.class);
	}

	@Test
	void 원인을_지정해_다시_확정하면_근거_확인_재분석을_문서_자원으로_남긴다() {
		Prepared certification = supplements.prepare(ProfileFields.CERTIFICATIONS,
			json("{\"certType\":\"ISO_9001\",\"certNo\":\"Q-1\"}"), json("{\"name\":\"ISO 9001\"}"));
		UUID review = insertReview();

		UUID dispatch = transactions.execute(status -> {
			supplements.insert(certification, companyId, userId, review, now());
			return finalizer.finalizeForMemberChange(companyId, DocumentReviewSupplements.CHANGE_REASON, userId,
				Cause.evidenceConfirmed(documentId, 3));
		});

		assertThat(dispatch).isNotNull();
		assertThat(jdbc.queryForMap("""
			SELECT event_type, trigger_type, change_type, aggregate_type, aggregate_id, data_basis,
			       requested_by_user_id, payload_json->'changedResource'->>'version' AS version
			FROM company_outbox_events WHERE id = ?
			""", dispatch)).containsEntry("event_type", "company.evidence.confirmed.v1")
			.containsEntry("trigger_type", "COMPANY_EVIDENCE_CONFIRMED").containsEntry("change_type", "ADDED")
			.containsEntry("aggregate_type", "COMPANY_DOCUMENT").containsEntry("aggregate_id", documentId)
			.containsEntry("data_basis", "COMPANY_SHARED").containsEntry("requested_by_user_id", userId)
			.containsEntry("version", "3");
		assertThat(jdbc.queryForObject("""
			SELECT change_reason FROM company_profile_revisions
			WHERE company_id = ? AND data_basis = 'COMPANY_SHARED' ORDER BY revision_no DESC LIMIT 1
			""", String.class, companyId)).isEqualTo("DOCUMENT_REVIEW");
	}

	@Test
	void 문서를_지우면_그_문서_확인값이_최신인_항목만_삭제_버전을_더한다() {
		Prepared kept = supplements.prepare(ProfileFields.CERTIFICATIONS, json("{\"certType\":\"VENTURE\"}"),
			json("{\"name\":\"벤처기업\"}"));
		Prepared edited = supplements.prepare(ProfileFields.CERTIFICATIONS, json("{\"certType\":\"INNOBIZ\"}"),
			json("{\"name\":\"이노비즈\"}"));
		Prepared other = supplements.prepare(ProfileFields.CERTIFICATIONS, json("{\"certType\":\"MAINBIZ\"}"),
			json("{\"name\":\"메인비즈\"}"));
		UUID otherDocument = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_documents (id, company_id, uploaded_by_user_id, document_type, original_name,
			                               uploaded_at, document_status)
			VALUES (?, ?, ?, 'CERTIFICATE', '다른 문서.pdf', now(), 'PROCESSED')
			""", otherDocument, companyId, userId);
		UUID review = insertReview();
		UUID otherReview = insertReview(otherDocument);
		transactions.executeWithoutResult(status -> {
			supplements.insert(kept, companyId, userId, review, now());
			supplements.insert(edited, companyId, userId, review, now());
			supplements.insert(other, companyId, userId, otherReview, now());
		});
		// 확인 뒤 회원이 6.11로 고친 항목(최신이 직접 입력)
		jdbc.update("""
			INSERT INTO user_supplements (id, company_id, author_user_id, field_code, value_json, scope_json,
			    supplement_type, verification_status, submitted_at, supersedes_ref, item_id, item_version, item_status)
			SELECT ?, company_id, author_user_id, field_code, '{"name":"이노비즈(수정)"}'::jsonb, scope_json,
			       'DIRECT_INPUT', 'UNVERIFIED', now(), id, item_id, 2, 'ACTIVE'
			FROM user_supplements WHERE item_id = ?
			""", IdGenerator.newId(), edited.itemId());

		assertThat(supplements.findDocumentItems(companyId, documentId))
			.extracting(DocumentReviewSupplements.DocumentItem::itemId).containsExactly(kept.itemId());
		List<UUID> deleted = transactions.execute(status ->
			supplements.deleteDocumentItems(companyId, documentId, null, now()));

		assertThat(deleted).containsExactly(kept.itemId());
		assertThat(jdbc.queryForList("""
			SELECT item_id::text || ':' || item_version || ':' || item_status || ':' || (author_user_id = ?)
			FROM user_supplements WHERE company_id = ? AND item_version = (
			    SELECT max(l.item_version) FROM user_supplements l WHERE l.item_id = user_supplements.item_id)
			ORDER BY item_id
			""", String.class, userId, companyId)).containsExactlyInAnyOrder(kept.itemId() + ":2:DELETED:true",
			edited.itemId() + ":2:ACTIVE:true", other.itemId() + ":1:ACTIVE:true");
	}

	@Test
	void 문서_삭제_원인은_프로필이_그대로여도_연결_회원용_재분석을_남긴다() {
		transactions.executeWithoutResult(status -> finalizer.finalizeProfile(companyId, "TEST"));

		UUID dispatch = transactions.execute(status -> finalizer.finalizeForMemberChange(companyId,
			DocumentReviewSupplements.CHANGE_REASON, userId, Cause.evidenceDeleted(documentId, 3)));

		assertThat(dispatch).isNotNull();
		assertThat(jdbc.queryForMap("""
			SELECT event_type, trigger_type, change_type, aggregate_type, aggregate_id, data_basis
			FROM company_outbox_events WHERE id = ?
			""", dispatch)).containsEntry("event_type", "company.evidence.deleted.v1")
			.containsEntry("trigger_type", "COMPANY_EVIDENCE_DELETED").containsEntry("change_type", "REMOVED")
			.containsEntry("aggregate_type", "COMPANY_DOCUMENT").containsEntry("aggregate_id", documentId)
			.containsEntry("data_basis", "COMPANY_SHARED");
		// 프로필 변경 원인은 내용이 같으면 그대로 남기지 않는다
		UUID unchanged = transactions.execute(status -> finalizer.finalizeForMemberChange(companyId,
			ProfileItemService.CHANGE_REASON, userId, false));
		assertThat(unchanged).isNull();
	}

	@Test
	void 공개_프로필도_바뀌면_공개_범위는_프로필_변경으로_보낸다() {
		// 관리자 후보가 있으면 PUBLIC_ONLY 첫 확정도 재분석 대상이다
		UUID candidate = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO users (id, email_normalized, email_domain, display_name, password_hash, service_role,
			                   account_status, email_verified_at)
			VALUES (?, ?, 'sai42.kr', '후보', '{bcrypt}hash', 'USER', 'ACTIVE', now())
			""", candidate, "candidate-" + candidate + "@sai42.kr");
		jdbc.update("""
			INSERT INTO company_members (id, user_id, company_id, company_role, connection_status, created_at)
			VALUES (?, ?, ?, 'ADMIN_CANDIDATE', 'AFFILIATION_REQUIRED', now() - interval '1 hour')
			""", IdGenerator.newId(), candidate, companyId);
		Prepared certification = supplements.prepare(ProfileFields.CERTIFICATIONS,
			json("{\"certType\":\"ISO_9001\",\"certNo\":\"Q-2\"}"), json("{\"name\":\"ISO 9001\"}"));
		UUID review = insertReview();

		transactions.executeWithoutResult(status -> {
			supplements.insert(certification, companyId, userId, review, now());
			finalizer.finalizeForMemberChange(companyId, DocumentReviewSupplements.CHANGE_REASON, userId,
				Cause.evidenceConfirmed(documentId, 3));
		});

		assertThat(jdbc.queryForList("""
			SELECT data_basis || ':' || trigger_type FROM company_outbox_events WHERE company_id = ? ORDER BY data_basis
			""", String.class, companyId))
			.containsExactly("COMPANY_SHARED:COMPANY_EVIDENCE_CONFIRMED", "PUBLIC_ONLY:COMPANY_PROFILE_CHANGED");
	}

	// 문서 → 처리 시도 → 값 후보 → 확인 기록(079). 같은 기업 문서다
	private UUID insertReview() {
		return insertReview(documentId);
	}

	// 문서마다 시도 번호가 겹치지 않게 늘린다
	private UUID insertReview(UUID document) {
		attempt++;
		UUID run = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extraction_runs (id, company_document_id, run_status, attempt_no,
			    content_version, file_hash, extraction_version, item_count)
			VALUES (?, ?, 'SUCCEEDED', ?, 3, 'hash', ?, 1)
			""", run, document, attempt, attempt);
		UUID value = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_extracted_values (id, company_document_extraction_run_id, field_code, item_order,
			    proposed_value_json, location_json, proposal_status, candidate_id)
			VALUES (?, ?, 'CERTIFICATION.certificationName', 0, '{"value":"ISO 9001"}'::jsonb, '{}'::jsonb, 'PROPOSED',
			        'cand-1.certificationName')
			""", value, run);
		UUID review = IdGenerator.newId();
		jdbc.update("""
			INSERT INTO company_document_value_reviews (id, company_document_extracted_value_id, reviewer_user_id,
			    review_result, final_value_json, reviewed_at)
			VALUES (?, ?, ?, 'ACCEPT', '{"name":"ISO 9001"}'::jsonb, now())
			""", review, value, userId);
		return review;
	}

	private JsonNode json(String text) {
		return jsonMapper.readTree(text);
	}

	private static Instant now() {
		return Instant.now().truncatedTo(ChronoUnit.MICROS);
	}
}
