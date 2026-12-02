package a509.sai42.common.audit;

import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.logging.RequestIdContext;

/**
 * 운영 감사 이력(ERD 141 operator_audit_logs, OPS-004). 추가 전용이며 운영자의 조회·판정·권한 변경·파기 행위를 남긴다.
 * 원문 서류·인증 코드·토큰·비밀번호는 before/after에 넣지 않는다. 처리와 같은 트랜잭션에서 부른다.
 */
@Repository
public class OperatorAuditLogRepository {

	private final NamedParameterJdbcTemplate jdbc;

	OperatorAuditLogRepository(NamedParameterJdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * @param companyId  관련 기업. 없으면 null
	 * @param beforeJson 바뀌기 전 상태(JSON 객체). 없으면 null
	 * @param afterJson  바뀐 뒤 상태(JSON 객체). 없으면 null
	 * @param reason     처리 사유. 없으면 null
	 */
	public void record(UUID operatorUserId, UUID companyId, String targetType, UUID targetId, String actionType,
		String beforeJson, String afterJson, String reason) {
		jdbc.update("""
			INSERT INTO operator_audit_logs (id, operator_user_id, company_id, target_type, target_id, action_type,
			    before_state_json, after_state_json, reason, request_id)
			VALUES (:id, :operator, :company, :targetType, :targetId, :action, CAST(:before AS jsonb),
			        CAST(:after AS jsonb), :reason, :requestId)
			""", new MapSqlParameterSource().addValue("id", IdGenerator.newId()).addValue("operator", operatorUserId)
			.addValue("company", companyId).addValue("targetType", targetType).addValue("targetId", targetId)
			.addValue("action", actionType).addValue("before", beforeJson).addValue("after", afterJson)
			.addValue("reason", reason).addValue("requestId", RequestIdContext.currentOrSystem()));
	}
}
