package a509.sai42.company.affiliation.operator;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.audit.OperatorAuditLogRepository;
import a509.sai42.common.response.CursorCodec;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.operator.OperatorAuditLogQueryRepository.Filter;
import a509.sai42.company.affiliation.operator.OperatorAuditLogQueryRepository.Position;
import a509.sai42.company.affiliation.operator.OperatorAuditLogQueryRepository.Row;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 운영 감사 이력 조회(OPS-004 "감사 이력을 확인할 수 있다"). 지금은 서비스 운영자 누구나 볼 수 있다(감사 열람 권한은 따로 나누지
 * 않는다). 조회한 사실과 조건도 감사 이력에 남긴다.
 */
@Service
public class OperatorAuditLogService {

	static final String TARGET_TYPE = "OPERATOR_AUDIT_LOG";
	static final String VIEWED = "AUDIT_LOGS_VIEWED";

	private final OperatorAccessAudit access;
	private final OperatorAuditLogQueryRepository logs;
	private final OperatorAuditLogRepository auditLogs;
	private final CompanyRepository companies;
	private final JsonMapper jsonMapper;

	OperatorAuditLogService(OperatorAccessAudit access, OperatorAuditLogQueryRepository logs,
		OperatorAuditLogRepository auditLogs, CompanyRepository companies, JsonMapper jsonMapper) {
		this.access = access;
		this.logs = logs;
		this.auditLogs = auditLogs;
		this.companies = companies;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @throws a509.sai42.common.exception.BusinessException 403(운영자 아님), 422(잘못된 cursor)
	 */
	@Transactional
	public CursorPage<AuditLogView> list(UUID operatorId, Filter filter, String cursor, int size) {
		access.requireOperator(operatorId, TARGET_TYPE, operatorId);
		Position before = CursorCodec.decode(cursor, 2,
			parts -> new Position(Instant.parse(parts[0]), UUID.fromString(parts[1])));
		List<Row> rows = logs.find(filter, before, size + 1);
		boolean hasNext = rows.size() > size;
		List<AuditLogView> items = rows.stream().limit(size).map(this::view).toList();
		// 조회 기록은 결과를 읽은 뒤 남긴다(이번 결과에 자기 조회 기록이 섞이지 않게)
		// 기업 칸은 실제 있는 기업만(없는 ID는 조회 조건 JSON에만 남는다)
		UUID company = filter.companyId() != null && companies.existsById(filter.companyId()) ? filter.companyId() : null;
		auditLogs.record(operatorId, company, TARGET_TYPE, operatorId, VIEWED, null,
			jsonMapper.writeValueAsString(conditions(filter)), null);
		AuditLogView last = hasNext ? items.getLast() : null;
		return new CursorPage<>(items, last == null ? null : CursorCodec.encode(last.occurredAt(), last.auditLogId()),
			hasNext);
	}

	// 조회 조건(값이 있는 것만)
	private static Map<String, Object> conditions(Filter filter) {
		Map<String, Object> conditions = new LinkedHashMap<>();
		putIfPresent(conditions, "operatorId", filter.operatorId());
		putIfPresent(conditions, "companyId", filter.companyId());
		putIfPresent(conditions, "targetType", filter.targetType());
		putIfPresent(conditions, "targetId", filter.targetId());
		putIfPresent(conditions, "actionType", filter.actionType());
		putIfPresent(conditions, "from", filter.from());
		putIfPresent(conditions, "to", filter.to());
		return conditions;
	}

	private static void putIfPresent(Map<String, Object> map, String key, Object value) {
		if (value != null) {
			map.put(key, value.toString());
		}
	}

	private AuditLogView view(Row row) {
		return new AuditLogView(row.id(), new Operator(row.operatorId(), row.operatorName()),
			row.companyId() == null ? null : new Company(row.companyId(), row.companyName()), row.targetType(),
			row.targetId(), row.actionType(), json(row.beforeState()), json(row.afterState()), row.reason(),
			row.requestId(), row.occurredAt());
	}

	private JsonNode json(String value) {
		return value == null ? null : jsonMapper.readTree(value);
	}

	/**
	 * @param beforeState 바뀌기 전 상태. 없으면 null(조회 기록 등)
	 * @param afterState  바뀐 뒤 상태 또는 조회 조건. 없으면 null
	 * @param requestId   같은 요청에서 남은 기록을 묶는 요청 ID(서버 시작 작업이면 system-로 시작)
	 */
	public record AuditLogView(UUID auditLogId, Operator operator, Company company, String targetType, UUID targetId,
							   String actionType, JsonNode beforeState, JsonNode afterState, String reason,
							   String requestId, Instant occurredAt) {
	}

	/**
	 * @param name 이름(탈퇴면 "탈퇴한 회원")
	 */
	public record Operator(UUID userId, String name) {
	}

	public record Company(UUID companyId, String name) {
	}
}
