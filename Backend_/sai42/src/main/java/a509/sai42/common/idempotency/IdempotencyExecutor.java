package a509.sai42.common.idempotency;

import java.util.function.Function;

import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import a509.sai42.common.idempotency.ClaimResult.Claim;
import a509.sai42.common.idempotency.ClaimResult.Claimed;
import a509.sai42.common.idempotency.ClaimResult.Replay;

/**
 * 멱등 처리 흐름을 감싼다. 컨트롤러(트랜잭션 밖)에서 호출한다(선점 커밋 → 업무 트랜잭션 순서).
 *
 * <pre>
 * IdempotencyScope scope = IdempotencyScope.of(userId, "POST", request.getRequestURI(), idempotencyKey);
 * String hash = RequestHasher.builder().add("body", body).addFileHash("file", fileSha256).build();
 * DocumentResponse response = idempotencyExecutor.execute(scope, hash,
 *     claim -> documentService.upload(claim, userId, companyId, file),        // @Transactional, 안에서 complete(claim, ...)
 *     replay -> documentQueryService.getCurrent(userId, replay.resourceId())); // 권한 재검사 + 현재 상태
 * </pre>
 */
@Component
public class IdempotencyExecutor {

	private final IdempotencyService idempotencyService;

	public IdempotencyExecutor(IdempotencyService idempotencyService) {
		this.idempotencyService = idempotencyService;
	}

	public <T> T execute(IdempotencyScope scope, String requestHash, Function<Claim, T> action,
		Function<Replay, T> onReplay) {
		if (TransactionSynchronizationManager.isActualTransactionActive()) {
			throw new IllegalStateException("IdempotencyExecutor는 트랜잭션 밖에서 호출해야 합니다.");
		}
		ClaimResult result = idempotencyService.claim(scope, requestHash);
		if (result instanceof Replay replay) {
			return onReplay.apply(replay);
		}
		Claim claim = ((Claimed)result).claim();
		try {
			return action.apply(claim);
		} catch (RuntimeException | Error e) {
			idempotencyService.fail(claim);
			throw e;
		}
	}
}
