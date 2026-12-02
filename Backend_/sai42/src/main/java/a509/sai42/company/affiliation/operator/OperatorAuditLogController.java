package a509.sai42.company.affiliation.operator;

import java.time.Instant;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.response.CursorPage;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.company.affiliation.operator.OperatorAuditLogQueryRepository.Filter;
import a509.sai42.company.affiliation.operator.OperatorAuditLogService.AuditLogView;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;

/**
 * 운영 감사 이력 조회(OPS-004). 서비스 운영자만.
 */
@RestController
class OperatorAuditLogController {

	private final OperatorAuditLogService auditLogs;

	OperatorAuditLogController(OperatorAuditLogService auditLogs) {
		this.auditLogs = auditLogs;
	}

	/**
	 * 최신순. 조건은 모두 선택이다.
	 *
	 * @param targetType 대상 종류(예: AFFILIATION_REQUEST). targetId와 함께 쓰면 그 대상의 처리 이력
	 * @param from       이 시각부터(포함, ISO-8601)
	 * @param to         이 시각 전까지(포함하지 않음)
	 * @param size       기본 20, 최대 100
	 */
	@GetMapping("/api/v1/operator/audit-logs")
	ApiResponse<CursorPage<AuditLogView>> list(@CurrentUser UUID userId,
		@RequestParam(required = false) UUID operatorId,
		@RequestParam(required = false) UUID companyId,
		@RequestParam(required = false) @Size(max = 100) String targetType,
		@RequestParam(required = false) UUID targetId,
		@RequestParam(required = false) @Size(max = 100) String actionType,
		@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
		@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
		@RequestParam(required = false) @Size(max = 200) String cursor,
		@RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
		return ApiResponse.ok(auditLogs.list(userId,
			new Filter(operatorId, companyId, blankToNull(targetType), targetId, blankToNull(actionType), from, to),
			cursor, size));
	}

	private static String blankToNull(String value) {
		return value == null || value.isBlank() ? null : value.strip();
	}
}
