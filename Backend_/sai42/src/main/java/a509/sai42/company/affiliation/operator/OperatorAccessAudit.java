package a509.sai42.company.affiliation.operator;

import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.audit.OperatorAuditLogRepository;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.api.MembershipQueryService;

/**
 * 운영자 민감 정보(소속 확인 상세·제출 서류·처리, 감사 이력, 파기 재시도) 접근 확인과 거부 기록(OPS-004, 기능명세 예외 처리
 * "운영자 권한 없는 요청 접근: 차단하고 접근 시도를 감사 로그에 기록").
 * <ul>
 *   <li>NOT_OPERATOR: 서비스 운영자가 아닌 사용자(403). 기록의 사용자 칸은 요청한 사용자다</li>
 *   <li>ASSIGNED_TO_OTHER: 다른 운영자가 맡은 진행 중 요청(409)</li>
 * </ul>
 * 거부된 요청은 되돌려지므로 기록은 그 트랜잭션이 끝난 뒤 따로 남긴다(트랜잭션 밖이면 바로). 잠근 기업 행을 기다리지 않는다.
 * 기록에 실패해도 원래 거부 응답은 그대로 나간다(로그만 남김).
 */
@Component
public class OperatorAccessAudit {

	static final String DENIED = "OPERATOR_ACCESS_DENIED";
	static final String NOT_OPERATOR = "NOT_OPERATOR";
	static final String ASSIGNED_TO_OTHER = "ASSIGNED_TO_OTHER";

	private static final Logger log = LoggerFactory.getLogger(OperatorAccessAudit.class);

	private final MembershipQueryService memberships;
	private final OperatorAuditLogRepository auditLogs;
	private final TransactionTemplate newTransaction;

	OperatorAccessAudit(MembershipQueryService memberships, OperatorAuditLogRepository auditLogs,
		PlatformTransactionManager transactionManager) {
		this.memberships = memberships;
		this.auditLogs = auditLogs;
		// 끝난 트랜잭션의 연결에 섞이지 않게 항상 새 트랜잭션으로 남긴다
		this.newTransaction = new TransactionTemplate(transactionManager);
		this.newTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	/**
	 * 서비스 운영자인지 확인한다. 아니면 거부를 기록하고 원래 예외(403 등)를 그대로 던진다.
	 *
	 * @param targetType 접근하려던 대상 종류(감사 이력 target_type)
	 * @param targetId   접근하려던 대상 ID
	 */
	public void requireOperator(UUID userId, String targetType, UUID targetId) {
		try {
			memberships.requireOperator(userId);
		} catch (BusinessException e) {
			denied(userId, null, targetType, targetId, NOT_OPERATOR);
			throw e;
		}
	}

	/**
	 * 다른 운영자가 맡은 진행 중 소속 확인 요청이다. 거부를 기록하고 던질 409를 돌려준다.
	 */
	public BusinessException assignedToOther(UUID operatorId, UUID companyId, UUID requestId) {
		denied(operatorId, companyId, OperatorAffiliationQueryService.TARGET_TYPE, requestId, ASSIGNED_TO_OTHER);
		return new BusinessException(CommonErrorCode.STATE_CONFLICT, "다른 운영자가 처리 중인 요청입니다.");
	}

	private void denied(UUID userId, UUID companyId, String targetType, UUID targetId, String reason) {
		if (!TransactionSynchronizationManager.isSynchronizationActive()) {
			record(userId, companyId, targetType, targetId, reason);
			return;
		}
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCompletion(int status) {
				record(userId, companyId, targetType, targetId, reason);
			}
		});
	}

	private void record(UUID userId, UUID companyId, String targetType, UUID targetId, String reason) {
		try {
			newTransaction.executeWithoutResult(status ->
				auditLogs.record(userId, companyId, targetType, targetId, DENIED, null, null, reason));
		} catch (RuntimeException e) {
			log.warn("운영자 접근 거부를 감사 이력에 남기지 못했습니다: targetType={} targetId={} reason={} cause={}",
				targetType, targetId, reason, e.getClass().getSimpleName());
		}
	}
}
