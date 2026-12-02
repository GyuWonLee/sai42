package a509.sai42.common.idempotency;

import java.util.UUID;

/**
 * 멱등 키 선점 결과.
 */
public sealed interface ClaimResult {

	/**
	 * 이 요청이 처리 권한을 얻었다. 업무 트랜잭션 안에서 IdempotencyService.complete(claim, ...)를 호출해야 한다.
	 */
	record Claimed(Claim claim) implements ClaimResult {
	}

	/**
	 * 같은 키·같은 본문으로 이미 완료된 요청이다. 저장된 응답을 그대로 돌려주지 않고,
	 * 현재 권한을 다시 검사한 뒤 resourceId로 리소스의 현재 상태를 조회해 반환한다.
	 */
	record Replay(String resourceType, UUID resourceId, Integer responseStatus) implements ClaimResult {
	}

	/**
	 * 선점 증표. complete·fail은 이 lease_token·version이 현재 행과 같을 때만 반영된다.
	 */
	record Claim(UUID recordId, UUID leaseToken, long version) {
	}
}
