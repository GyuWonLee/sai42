package a509.sai42.user.policy;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import com.fasterxml.jackson.annotation.JsonUnwrapped;

import a509.sai42.common.entity.IdGenerator;

/**
 * 약관 버전(ERD 144)·동의 이력(145) 저장·조회. 약관 버전은 마이그레이션으로만 넣는다(앱은 읽기만).
 */
@Repository
class PolicyDocumentRepository {

	private static final String COLUMNS = """
		id, policy_type, version, title, is_required, effective_at, content_hash""";

	private final NamedParameterJdbcTemplate jdbc;

	PolicyDocumentRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * 종류마다 지금 적용 중인 버전: 시작 시각이 지났고 은퇴하지 않은 것 중 가장 최근에 시작한 것.
	 */
	List<PolicyDocument> findCurrent(Instant now) {
		return jdbc.query("""
			SELECT DISTINCT ON (policy_type) %s
			FROM policy_document_versions
			WHERE effective_at <= :now AND (retired_at IS NULL OR retired_at > :now)
			ORDER BY policy_type, effective_at DESC, id DESC
			""".formatted(COLUMNS), new MapSqlParameterSource("now", Timestamp.from(now)),
			(rs, rowNum) -> document(rs));
	}

	Optional<PolicyDocumentContent> find(UUID id) {
		return jdbc.query("""
			SELECT %s, content FROM policy_document_versions WHERE id = :id
			""".formatted(COLUMNS), new MapSqlParameterSource("id", id),
			(rs, rowNum) -> new PolicyDocumentContent(document(rs), rs.getString("content"))).stream().findFirst();
	}

	/**
	 * 받은 순서대로 동의 이력을 한 문장으로 남긴다. 순번은 그 사용자의 마지막 순번 다음부터다. 호출자는 사용자 행을 만든(또는
	 * 잠근) 트랜잭션 안에서 부른다(ERD 145: 순번은 사용자 행 잠금 아래에서 발급).
	 */
	void insertEvents(UUID userId, List<UUID> versionIds, String decision, String requestId, Instant now) {
		if (versionIds.isEmpty()) {
			return;
		}
		UUID[] ids = versionIds.stream().map(versionId -> IdGenerator.newId()).toArray(UUID[]::new);
		jdbc.update("""
			INSERT INTO user_consent_events (id, user_id, policy_document_version_id, decision, occurred_at, request_id,
			                                 event_sequence)
			SELECT e.id, :userId, e.version_id, :decision, :now, :requestId,
			       (SELECT COALESCE(MAX(event_sequence), 0) FROM user_consent_events WHERE user_id = :userId) + e.ord
			FROM unnest(CAST(:ids AS uuid[]), CAST(:versionIds AS uuid[])) WITH ORDINALITY AS e(id, version_id, ord)
			""", new MapSqlParameterSource("userId", userId).addValue("decision", decision)
			.addValue("now", Timestamp.from(now)).addValue("requestId", requestId).addValue("ids", ids)
			.addValue("versionIds", versionIds.toArray(UUID[]::new)));
	}

	List<ConsentEvent> findEvents(UUID userId) {
		return jdbc.query("""
			SELECT e.policy_document_version_id, p.policy_type, p.version, p.title, e.decision, e.occurred_at
			FROM user_consent_events e
			JOIN policy_document_versions p ON p.id = e.policy_document_version_id
			WHERE e.user_id = :userId
			ORDER BY e.event_sequence DESC
			""", new MapSqlParameterSource("userId", userId),
			(rs, rowNum) -> new ConsentEvent(rs.getObject("policy_document_version_id", UUID.class),
				rs.getString("policy_type"), rs.getString("version"), rs.getString("title"), rs.getString("decision"),
				rs.getTimestamp("occurred_at").toInstant()));
	}

	/**
	 * 그 사용자의 한 종류 약관 동의 이력 중 가장 마지막 것(순번 기준). 없으면 empty.
	 */
	Optional<ConsentEvent> findLatestEvent(UUID userId, String policyType) {
		return jdbc.query("""
			SELECT e.policy_document_version_id, p.policy_type, p.version, p.title, e.decision, e.occurred_at
			FROM user_consent_events e
			JOIN policy_document_versions p ON p.id = e.policy_document_version_id
			WHERE e.user_id = :userId AND p.policy_type = :policyType
			ORDER BY e.event_sequence DESC
			LIMIT 1
			""", new MapSqlParameterSource("userId", userId).addValue("policyType", policyType),
			(rs, rowNum) -> new ConsentEvent(rs.getObject("policy_document_version_id", UUID.class),
				rs.getString("policy_type"), rs.getString("version"), rs.getString("title"), rs.getString("decision"),
				rs.getTimestamp("occurred_at").toInstant())).stream().findFirst();
	}

	private static PolicyDocument document(ResultSet rs) throws SQLException {
		return new PolicyDocument(rs.getObject("id", UUID.class), rs.getString("policy_type"),
			rs.getString("version"), rs.getString("title"), rs.getBoolean("is_required"),
			rs.getTimestamp("effective_at").toInstant(), rs.getString("content_hash"));
	}

	/**
	 * @param required    가입 때 반드시 동의해야 하는 문서
	 * @param contentHash 본문 UTF-8의 SHA-256(16진). 화면이 받은 본문과 대조할 수 있다
	 */
	record PolicyDocument(UUID policyDocumentVersionId, String policyType, String version, String title,
						  boolean required, Instant effectiveAt, String contentHash) {
	}

	/**
	 * 목록 칸에 본문(마크다운)을 더한 것(6.23 상세).
	 */
	record PolicyDocumentContent(@JsonUnwrapped PolicyDocument document, String content) {
	}

	record ConsentEvent(UUID policyDocumentVersionId, String policyType, String version, String title,
						String decision, Instant occurredAt) {
	}
}
