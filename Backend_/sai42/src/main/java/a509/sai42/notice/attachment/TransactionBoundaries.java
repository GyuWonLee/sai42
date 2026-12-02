package a509.sai42.notice.attachment;

import java.util.Objects;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 첨부 저장·정리의 트랜잭션 경계. 받은 템플릿의 트랜잭션 관리자로 전파 방식만 다른 템플릿을 만든다.
 */
final class TransactionBoundaries {

	private TransactionBoundaries() {
	}

	/** 호출한 쪽 트랜잭션과 무관하게 새 트랜잭션으로 바로 커밋한다. */
	static TransactionTemplate requiresNew(TransactionTemplate base) {
		return withPropagation(base, TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	/** 기본 전파. 트랜잭션 밖 진입점에서만 쓰므로 항상 새 트랜잭션이 된다. */
	static TransactionTemplate required(TransactionTemplate base) {
		return withPropagation(base, TransactionDefinition.PROPAGATION_REQUIRED);
	}

	/** 현재 스레드에 실제 트랜잭션이 열려 있는지. */
	static boolean transactionActive() {
		return TransactionSynchronizationManager.isActualTransactionActive();
	}

	/**
	 * 외부 저장소 호출이 있는 진입점은 트랜잭션 밖에서만 실행한다. 안이면 아무것도 하지 않고 거절한다.
	 */
	static void requireNoActiveTransaction(String operation) {
		if (transactionActive()) {
			throw new IllegalStateException(operation + "은(는) 트랜잭션 밖에서 실행해야 합니다.");
		}
	}

	private static TransactionTemplate withPropagation(TransactionTemplate base, int propagation) {
		PlatformTransactionManager manager = Objects.requireNonNull(base.getTransactionManager(), "transactionManager");
		TransactionTemplate template = new TransactionTemplate(manager);
		template.setIsolationLevel(base.getIsolationLevel());
		template.setTimeout(base.getTimeout());
		template.setPropagationBehavior(propagation);
		return template;
	}
}
