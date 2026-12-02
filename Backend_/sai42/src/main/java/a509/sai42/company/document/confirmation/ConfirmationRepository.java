package a509.sai42.company.document.confirmation;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 문서 값 확인(6.13)의 처리 시도(077)·값 후보(078)·확인 기록(079). 079는 추가만 한다(수정·삭제 경로 없음). 079에는 기업 칸이 없어
 * 079 → 078 → 077 → 075로 같은 기업인지 확인하고 쓴다.
 */
@Repository
class ConfirmationRepository {

	private final NamedParameterJdbcTemplate jdbc;

	ConfirmationRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 이 기업·문서의 처리 시도를 잠그고 읽는다(같은 시도 확인이 겹치지 않게). 없거나 삭제된 문서·다른 기업이면 empty.
	 */
	Optional<Run> lockRun(UUID companyId, UUID documentId, UUID runId) {
		return jdbc.query("""
			SELECT r.run_status, r.content_version,
			       r.attempt_no = (SELECT max(x.attempt_no) FROM company_document_extraction_runs x
			                       WHERE x.company_document_id = r.company_document_id) AS latest
			FROM company_document_extraction_runs r
			JOIN company_documents d ON d.id = r.company_document_id
			WHERE r.id = :runId AND d.id = :documentId AND d.company_id = :companyId AND d.document_status <> 'DELETED'
			FOR UPDATE OF r
			""", ids(companyId, documentId, runId), (rs, rowNum) -> new Run(rs.getString("run_status"),
			rs.getLong("content_version"), rs.getBoolean("latest"))).stream().findFirst();
	}

	/** 이 기업·문서 처리 시도의 확인 상태(재전송 응답). 없으면 empty. */
	Optional<String> confirmationStatus(UUID companyId, UUID documentId, UUID runId) {
		return jdbc.queryForList("""
			SELECT r.confirmation_status FROM company_document_extraction_runs r
			JOIN company_documents d ON d.id = r.company_document_id
			WHERE r.id = :runId AND d.id = :documentId AND d.company_id = :companyId
			""", ids(companyId, documentId, runId), String.class).stream().findFirst();
	}

	/** 시도의 값 후보 행(필드 하나가 한 행)과 확인 기록이 있는지. */
	List<ValueRow> values(UUID runId) {
		return jdbc.query("""
			SELECT v.id, v.field_code, COALESCE(v.proposed_value_json, '{}')::text AS proposed, v.proposal_status,
			       v.candidate_id,
			       EXISTS (SELECT 1 FROM company_document_value_reviews r
			               WHERE r.company_document_extracted_value_id = v.id) AS reviewed
			FROM company_document_extracted_values v
			WHERE v.company_document_extraction_run_id = :runId
			ORDER BY v.item_order, v.candidate_id
			""", new MapSqlParameterSource("runId", runId), (rs, rowNum) -> new ValueRow(rs.getObject("id", UUID.class),
			rs.getString("field_code"), rs.getString("proposed"), rs.getString("proposal_status"),
			rs.getString("candidate_id"), rs.getBoolean("reviewed")));
	}

	/**
	 * @param finalValueJson ACCEPT·CORRECT면 실제로 저장한 프로필 값. REJECT면 null
	 */
	void insertReview(UUID id, UUID valueId, UUID reviewerId, String result, String finalValueJson, Instant now) {
		jdbc.update("""
			INSERT INTO company_document_value_reviews (id, company_document_extracted_value_id, reviewer_user_id,
			    review_result, final_value_json, reviewed_at)
			VALUES (:id, :valueId, :reviewer, :result, CAST(:finalValue AS jsonb), :now)
			""", new MapSqlParameterSource("id", id).addValue("valueId", valueId).addValue("reviewer", reviewerId)
			.addValue("result", result).addValue("finalValue", finalValueJson).addValue("now", Timestamp.from(now)));
	}

	void updateConfirmationStatus(UUID runId, String status) {
		jdbc.update("""
			UPDATE company_document_extraction_runs SET confirmation_status = :status WHERE id = :id
			""", new MapSqlParameterSource("id", runId).addValue("status", status));
	}

	/** 이 기업의 재분석 요청(outbox)인지(재전송 응답에 처음 요청 ID를 돌려줄 때 확인). */
	boolean dispatchExists(UUID companyId, UUID dispatchRequestId) {
		return Boolean.TRUE.equals(jdbc.queryForObject("""
			SELECT EXISTS (SELECT 1 FROM company_outbox_events WHERE id = :id AND company_id = :companyId)
			""", new MapSqlParameterSource("id", dispatchRequestId).addValue("companyId", companyId), Boolean.class));
	}

	/** 이 시도의 확인으로 만든 보완 항목 ID(만든 순서). */
	List<UUID> createdItemIds(UUID runId) {
		return jdbc.queryForList("""
			SELECT s.item_id FROM user_supplements s
			JOIN company_document_value_reviews r ON r.id = s.company_document_value_review_id
			JOIN company_document_extracted_values v ON v.id = r.company_document_extracted_value_id
			WHERE v.company_document_extraction_run_id = :runId AND s.item_version = 1
			ORDER BY s.submitted_at, s.item_id
			""", new MapSqlParameterSource("runId", runId), UUID.class);
	}

	private static MapSqlParameterSource ids(UUID companyId, UUID documentId, UUID runId) {
		return new MapSqlParameterSource("companyId", companyId).addValue("documentId", documentId)
			.addValue("runId", runId);
	}

	/**
	 * @param latest 문서의 최신 시도인지
	 */
	record Run(String runStatus, long contentVersion, boolean latest) {
	}

	/**
	 * @param fieldCode    후보 종류.필드 이름(예: PROJECT.projectName)
	 * @param proposedJson {value, fieldStatus, ..., candidateId(AI 후보 ID), candidateStatus}
	 * @param candidateId  필드 후보 ID
	 * @param reviewed     확인 기록이 있는지
	 */
	record ValueRow(UUID id, String fieldCode, String proposedJson, String proposalStatus, String candidateId,
					boolean reviewed) {
	}
}
