package a509.sai42.company.outbox;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.audit.OperatorAuditLogRepository;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.outbox.OutboxDispatcher;
import a509.sai42.common.outbox.OutboxRequeue;
import a509.sai42.common.outbox.OutboxRequeue.Requeued;
import a509.sai42.common.response.CursorCodec;
import a509.sai42.common.response.CursorPage;
import a509.sai42.company.affiliation.operator.OperatorAccessAudit;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.outbox.OperatorReanalysisDispatchRepository.Position;
import a509.sai42.company.outbox.OperatorReanalysisDispatchRepository.Row;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 운영자 재분석 요청 확인·다시 보내기(`company` outbox 138, API 10.3 "FAILED는 운영 재처리 대상"). 서비스 운영자만.
 * <ul>
 *   <li>목록: FAILED와 오래 "준비 안 됨"으로 기다리는 요청을 찾는다. 요청 본문은 보여 주지 않고, 열람은 감사하지 않는다(소속 확인 목록과 같음)</li>
 *   <li>다시 보내기: FAILED만 QUEUED로 되돌린다(시도 횟수 0, 마지막 오류 유지). 감사 이력과 같은 트랜잭션</li>
 * </ul>
 */
@Service
public class OperatorReanalysisDispatchService {

	static final String TARGET_TYPE = "REANALYSIS_DISPATCH";
	static final String REQUEUED = "REANALYSIS_DISPATCH_REQUEUED";
	private static final String FAILED = DeliveryStatus.FAILED.name();

	private final MembershipQueryService memberships;
	private final OperatorAccessAudit access;
	private final OperatorReanalysisDispatchRepository dispatches;
	private final OutboxRequeue requeue;
	private final OperatorAuditLogRepository auditLogs;
	private final JsonMapper jsonMapper;

	OperatorReanalysisDispatchService(MembershipQueryService memberships, OperatorAccessAudit access,
		OperatorReanalysisDispatchRepository dispatches, OutboxRequeue requeue, OperatorAuditLogRepository auditLogs,
		JsonMapper jsonMapper) {
		this.memberships = memberships;
		this.access = access;
		this.dispatches = dispatches;
		this.requeue = requeue;
		this.auditLogs = auditLogs;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * 최신순(만든 시각). 조건은 모두 선택이다.
	 *
	 * @throws BusinessException 403(운영자 아님), 422(잘못된 cursor)
	 */
	@Transactional(readOnly = true)
	public CursorPage<DispatchItem> list(UUID operatorId, DeliveryStatus status, UUID companyId, String cursor,
		int size) {
		memberships.requireOperator(operatorId);
		Position before = CursorCodec.decode(cursor, 2,
			parts -> new Position(Instant.parse(parts[0]), UUID.fromString(parts[1])));
		List<Row> rows = dispatches.find(status == null ? null : status.name(), companyId, before, size + 1);
		boolean hasNext = rows.size() > size;
		List<DispatchItem> items = rows.stream().limit(size).map(DispatchItem::of).toList();
		DispatchItem last = hasNext ? items.getLast() : null;
		return new CursorPage<>(items,
			last == null ? null : CursorCodec.encode(last.createdAt(), last.dispatchRequestId()), hasNext);
	}

	/**
	 * FAILED 요청을 다시 발송 대기로 돌린다. 다음 발송 주기에 `reanalysis` 모듈로 다시 나간다.
	 *
	 * @throws BusinessException 403(운영자 아님), 404(없는 요청), 409 STATE_CONFLICT(FAILED가 아님)
	 */
	@Transactional
	public DispatchItem requeue(UUID operatorId, UUID dispatchRequestId) {
		access.requireOperator(operatorId, TARGET_TYPE, dispatchRequestId);
		Row current = dispatches.findById(dispatchRequestId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		if (!FAILED.equals(current.deliveryStatus())) {
			throw notFailed();
		}
		// 읽은 뒤 다른 운영자가 먼저 되돌렸으면 조건부 UPDATE가 0행이라 같은 409
		Requeued before = requeue.requeueFailed(CompanyOutboxDispatcher.TABLE, dispatchRequestId)
			.orElseThrow(OperatorReanalysisDispatchService::notFailed);
		ObjectNode beforeState = jsonMapper.createObjectNode().put("deliveryStatus", FAILED)
			.put("attemptCount", before.previousAttemptCount()).put("lastError", before.lastError());
		ObjectNode afterState = jsonMapper.createObjectNode().put("deliveryStatus", "QUEUED").put("attemptCount", 0);
		auditLogs.record(operatorId, before.companyId(), TARGET_TYPE, dispatchRequestId, REQUEUED,
			beforeState.toString(), afterState.toString(), null);
		return DispatchItem.of(dispatches.findById(dispatchRequestId).orElseThrow());
	}

	private static BusinessException notFailed() {
		return new BusinessException(CommonErrorCode.STATE_CONFLICT, "재시도 한도를 넘긴(FAILED) 요청만 다시 보낼 수 있습니다.");
	}

	public enum DeliveryStatus { QUEUED, DELIVERING, DELIVERED, FAILED }

	/**
	 * @param deliveryStatus QUEUED·DELIVERING·DELIVERED·FAILED. DELIVERED는 재분석 접수이지 분석 성공이 아니다
	 * @param lastError      마지막 오류(저장할 때 마스킹됨). 다시 보낸 뒤에도 남는다
	 * @param notReady       `reanalysis` 모듈이 "준비 안 됨"으로 기다리는 중(QUEUED이고 마지막 기록이 미준비). 시도 횟수에 세지 않는다
	 * @param nextRetryAt    다음 시도 시각. 없으면 다음 발송 주기에 보낸다
	 * @param deliveredAt    접수 시각. DELIVERED일 때만
	 */
	public record DispatchItem(UUID dispatchRequestId, UUID companyId, String companyName, String eventType,
							   String triggerType, String changeType, String dataBasis, String deliveryStatus,
							   int attemptCount, int maxAttempts, String lastError, boolean notReady,
							   Instant nextRetryAt, Instant createdAt, Instant deliveredAt) {

		static DispatchItem of(Row row) {
			return new DispatchItem(row.id(), row.companyId(), row.companyName(), row.eventType(), row.triggerType(),
				row.changeType(), row.dataBasis(), row.deliveryStatus(), row.attemptCount(), row.maxAttempts(),
				row.lastError(), "QUEUED".equals(row.deliveryStatus()) && OutboxDispatcher.isNotReady(row.lastError()),
				row.nextRetryAt(), row.createdAt(), row.deliveredAt());
		}
	}
}
