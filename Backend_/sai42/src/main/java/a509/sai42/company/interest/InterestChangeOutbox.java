package a509.sai42.company.interest;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import a509.sai42.common.entity.IdGenerator;
import tools.jackson.databind.json.JsonMapper;

/**
 * 관심 분야 변경 재분석 요청(API 명세 10.1 trigger INTEREST_INDUSTRIES_CHANGED). 변경과 같은 트랜잭션에 남긴다.
 * 변경은 연결된 일반 회원·관리자만 하므로 dataBasis는 COMPANY_SHARED다.
 *
 * <p>changedResource는 {type: COMPANY_INTERESTS, id: companyId, version: 변경 시각 epoch 마이크로초}다. 관심 분야는 프로필
 * 버전을 올리지 않으므로 sourceVersions.companyProfileVersion은 그 시점의 최신 확정 버전(없으면 null)이고, 관심 분야 변경끼리의
 * 선후는 changedResource.version으로 판단한다.
 */
@Component
class InterestChangeOutbox {

	static final String EVENT_TYPE = "company.interests.changed.v1";
	static final String TRIGGER = "INTEREST_INDUSTRIES_CHANGED";
	static final String RESOURCE_TYPE = "COMPANY_INTERESTS";
	private static final String DATA_BASIS = "COMPANY_SHARED";

	private final NamedParameterJdbcTemplate jdbc;
	private final JsonMapper jsonMapper;

	InterestChangeOutbox(NamedParameterJdbcTemplate jdbc, JsonMapper jsonMapper) {
		this.jdbc = jdbc;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @return 기록한 행 ID(= dispatchRequestId)
	 */
	UUID record(UUID companyId, UUID requestedBy, long version, Instant now) {
		Long profileVersion = jdbc.queryForObject("""
			SELECT max(revision_no) FROM company_profile_revisions
			WHERE company_id = :companyId AND data_basis = :dataBasis AND profile_status = 'FINALIZED'
			""", new MapSqlParameterSource("companyId", companyId).addValue("dataBasis", DATA_BASIS), Long.class);
		UUID id = IdGenerator.newId();
		Map<String, Object> changedResource = new LinkedHashMap<>();
		changedResource.put("type", RESOURCE_TYPE);
		changedResource.put("id", companyId.toString());
		changedResource.put("version", version);
		Map<String, Object> sourceVersions = new LinkedHashMap<>();
		sourceVersions.put("companyProfileVersion", profileVersion);
		sourceVersions.put("noticeVersionId", null);
		sourceVersions.put("noticeVersionNo", null);
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("dispatchRequestId", id.toString());
		payload.put("companyId", companyId.toString());
		payload.put("dataBasis", DATA_BASIS);
		payload.put("trigger", TRIGGER);
		payload.put("changeType", "MODIFIED");
		payload.put("changedResource", changedResource);
		payload.put("sourceVersions", sourceVersions);
		payload.put("affectedNoticeIds", List.of());
		payload.put("requestedAt", now.toString());
		jdbc.update("""
			INSERT INTO company_outbox_events (id, producer, event_type, aggregate_type, aggregate_id, company_id,
			    data_basis, requested_by_user_id, trigger_type, change_type, source_profile_version, payload_json,
			    occurred_at)
			VALUES (:id, 'BE1', :eventType, :aggregateType, :companyId, :companyId, :dataBasis, :requestedBy, :trigger,
			        'MODIFIED', :profileVersion, CAST(:payload AS jsonb), :now)
			""", new MapSqlParameterSource().addValue("id", id).addValue("eventType", EVENT_TYPE)
			.addValue("aggregateType", RESOURCE_TYPE).addValue("companyId", companyId)
			.addValue("dataBasis", DATA_BASIS).addValue("requestedBy", requestedBy).addValue("trigger", TRIGGER)
			.addValue("profileVersion", profileVersion)
			.addValue("payload", jsonMapper.writeValueAsString(payload)).addValue("now", Timestamp.from(now)));
		return id;
	}
}
