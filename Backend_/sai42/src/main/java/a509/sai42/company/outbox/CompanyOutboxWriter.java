package a509.sai42.company.outbox;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import a509.sai42.common.domain.DataBasis;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.outbox.ReanalysisRequest;
import a509.sai42.common.outbox.ReanalysisRequest.ChangedResource;
import a509.sai42.common.outbox.ReanalysisRequest.SourceVersions;
import jakarta.persistence.EntityManager;
import tools.jackson.databind.json.JsonMapper;

/**
 * `company` 재분석 요청 기록(ERD 138 company_outbox_events, API 명세 10.1). 업무 변경과 같은 트랜잭션에서 부른다.
 * 요청 본문(payload_json)은 발송기가 `reanalysis` 모듈에 넘기는 {@link ReanalysisRequest}와 같은 타입으로 만든다.
 */
@Component
public class CompanyOutboxWriter {

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;
	private final EntityManager entityManager;

	public CompanyOutboxWriter(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper, EntityManager entityManager) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
		this.entityManager = entityManager;
	}

	/**
	 * 같은 트랜잭션에서 JPA로 저장한 행(요청자 사용자·회원 등)을 먼저 DB에 반영한 뒤 JDBC로 기록한다(FK 대상).
	 *
	 * @return 기록한 행 ID(= dispatchRequestId)
	 */
	public UUID record(Event event) {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			entityManager.flush();
		}
		UUID id = IdGenerator.newId();
		ReanalysisRequest payload = new ReanalysisRequest(id, event.companyId(), event.dataBasis().name(),
			event.trigger(), event.changeType(), event.changedResource(),
			new SourceVersions(event.profileVersion(), null, null), List.of(), event.occurredAt());
		jdbc.update("""
			INSERT INTO company_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, company_id,
			    data_basis, requested_by_user_id, trigger_type, change_type, source_profile_version, payload_json,
			    occurred_at)
			VALUES (:id, 'BE1', :eventType, :aggregateType, :aggregateId, :companyId, :dataBasis, :requestedBy,
			        :trigger, :changeType, :profileVersion, CAST(:payload AS jsonb), :occurredAt)
			""", new MapSqlParameterSource().addValue("id", id).addValue("eventType", event.eventType())
			.addValue("aggregateType", event.changedResource().type())
			.addValue("aggregateId", UUID.fromString(event.changedResource().id()))
			.addValue("companyId", event.companyId()).addValue("dataBasis", event.dataBasis().name())
			.addValue("requestedBy", event.requestedBy()).addValue("trigger", event.trigger())
			.addValue("changeType", event.changeType()).addValue("profileVersion", event.profileVersion())
			.addValue("payload", jsonMapper.writeValueAsString(payload))
			.addValue("occurredAt", Timestamp.from(event.occurredAt())));
		return id;
	}

	/**
	 * @param changedResource 변경 자원. type·id가 outbox aggregate_type·aggregate_id가 된다
	 * @param requestedBy     변경을 일으킨 사용자(6.20 조회 권한). 시스템 변경이면 null
	 * @param profileVersion  그 시점 최신 확정 프로필 버전(sourceVersions.companyProfileVersion). 없으면 null
	 */
	public record Event(String eventType, UUID companyId, DataBasis dataBasis, String trigger, String changeType,
						ChangedResource changedResource, UUID requestedBy, Long profileVersion, Instant occurredAt) {
	}
}
