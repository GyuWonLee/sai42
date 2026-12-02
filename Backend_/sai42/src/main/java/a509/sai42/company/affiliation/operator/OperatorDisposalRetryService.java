package a509.sai42.company.affiliation.operator;

import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.audit.OperatorAuditLogRepository;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.affiliation.AffiliationDisposal;
import a509.sai42.company.affiliation.AffiliationDocumentDisposalJob;
import a509.sai42.company.affiliation.AffiliationDocumentDisposalJob.RetryClaim;
import a509.sai42.company.affiliation.AffiliationDocumentDisposalJob.State;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 운영자 수동 파기 재시도(OPS-004 파기 실패 재처리). 자동 재시도(1분부터 최대 1시간 간격)를 기다리지 않고 바로 다시 지운다.
 * <ol>
 *   <li>한 트랜잭션: 선점(자동 작업과 같은 잠금) + 감사 이력 "재시도 시작"(운영자·시도 ID). 커밋한 뒤에야 저장소를 부른다</li>
 *   <li>트랜잭션 밖: 저장소에서 지우고 파기 상태를 기록한다</li>
 *   <li>감사 이력 "재시도 결과"(같은 시도 ID). 지운 뒤 멈춰도 누가 시작했는지는 1에 남는다</li>
 * </ol>
 */
@Service
public class OperatorDisposalRetryService {

	static final String RETRY_STARTED = "AFFILIATION_DOCUMENT_DISPOSAL_RETRY_STARTED";
	static final String RETRIED = "AFFILIATION_DOCUMENT_DISPOSAL_RETRIED";

	private final OperatorAccessAudit access;
	private final AffiliationDocumentDisposalJob disposal;
	private final OperatorAuditLogRepository auditLogs;
	private final TransactionTemplate transactions;
	private final JsonMapper jsonMapper;

	OperatorDisposalRetryService(OperatorAccessAudit access, AffiliationDocumentDisposalJob disposal,
		OperatorAuditLogRepository auditLogs, TransactionTemplate transactions, JsonMapper jsonMapper) {
		this.access = access;
		this.disposal = disposal;
		this.auditLogs = auditLogs;
		this.transactions = transactions;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @return 다시 시도한 뒤의 파기 상태(SUCCEEDED 또는 다시 FAILED)
	 * @throws BusinessException 403(운영자 아님), 404(없는 요청), 409 STATE_CONFLICT(진행 중 요청, 파기 대기·실패가 아님,
	 *                           자동 작업이 먼저 파기를 시작함)
	 */
	public AffiliationDisposal retry(UUID operatorId, UUID verificationId) {
		access.requireOperator(operatorId, OperatorAffiliationQueryService.TARGET_TYPE, verificationId);
		State before = disposal.state(verificationId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		if (before.requestStatus().isOpen()) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "진행 중인 요청은 서류를 파기하지 않습니다.");
		}
		RetryClaim claim = transactions.execute(status -> {
			RetryClaim claimed = disposal.claimForRetry(verificationId)
				.orElseThrow(() -> new BusinessException(CommonErrorCode.STATE_CONFLICT, "다시 파기할 서류가 없거나 파기 중입니다."));
			auditLogs.record(operatorId, before.companyId(), OperatorAffiliationQueryService.TARGET_TYPE,
				verificationId, RETRY_STARTED, state(before.disposal()).toString(),
				attempt(claimed).toString(), null);
			return claimed;
		});
		// 결과는 이 시도가 자기 선점 토큰으로 기록한 상태다(다시 읽지 않아 뒤따른 시도의 상태가 섞이지 않는다)
		Optional<AffiliationDisposal> after = disposal.disposeClaimed(claim);
		ObjectNode result = after.map(this::state).orElseGet(() -> jsonMapper.createObjectNode().put("leaseLost", true))
			.put("attemptId", claim.attemptId().toString());
		auditLogs.record(operatorId, before.companyId(), OperatorAffiliationQueryService.TARGET_TYPE, verificationId,
			RETRIED, attempt(claim).toString(), result.toString(), null);
		return after.orElseThrow(() -> new BusinessException(CommonErrorCode.STATE_CONFLICT,
			"파기 결과를 기록하기 전에 다른 실행이 이어받았습니다. 상세에서 파기 상태를 다시 확인해 주세요."));
	}

	private ObjectNode attempt(RetryClaim claim) {
		return jsonMapper.createObjectNode().put("attemptId", claim.attemptId().toString());
	}

	// 감사 이력에는 상태·횟수·실패 코드만 남긴다(저장 위치·원문 없음)
	private ObjectNode state(AffiliationDisposal value) {
		return jsonMapper.createObjectNode().put("status", value.status().name())
			.put("attemptCount", value.attemptCount()).put("lastError", value.lastError());
	}
}
