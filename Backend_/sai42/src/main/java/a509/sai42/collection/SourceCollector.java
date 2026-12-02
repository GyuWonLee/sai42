package a509.sai42.collection;

import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 출처·도메인별 수집기(예: NTS 사업자 상태, G2B 낙찰). 작업자가 트랜잭션 밖에서 호출한다.
 * 외부 호출 결과는 {@link Progress#store}로 적재하고(점유 확인과 같은 트랜잭션), 쪽·기간을 넘기면
 * {@link Progress#save}로 진행 위치를 옮긴다. 둘 다 false·empty면 점유를 잃은 것이므로 즉시 {@link LeaseLost}로 멈춘다.
 * 수집기는 TransactionTemplate 등으로 직접 적재하지 않는다(점유 확인을 건너뛰게 됨).
 */
public interface SourceCollector {

	String sourceSystem();

	String domainCode();

	Outcome collect(SyncJob job, Progress progress);

	interface Progress {

		/**
		 * 진행 위치 저장. 점유가 끝났거나(다른 작업자가 가져감) 위치가 그사이 바뀌었으면 false이며, 수집기는 즉시 멈춘다.
		 */
		boolean save(Map<String, Object> checkpoint);

		/**
		 * 수집 결과 적재. 한 트랜잭션 안에서 작업 행을 잠그고 점유(PROCESSING·토큰·만료 전)를 확인한 뒤에만 writes를 실행한다.
		 * 점유를 잃었으면 아무것도 쓰지 않고 empty다. 늦게 온 응답이 다른 작업자의 관측과 섞이지 않게 한다.
		 *
		 * @param writes 적재 작업. null을 돌려주면 안 된다
		 */
		<T> Optional<T> storeResult(Supplier<T> writes);

		/**
		 * 결과 값이 없는 적재. 점유를 잃어 쓰지 않았으면 false.
		 */
		default boolean store(Runnable writes) {
			return storeResult(() -> {
				writes.run();
				return Boolean.TRUE;
			}).isPresent();
		}
	}

	sealed interface Outcome {
	}

	/**
	 * 정의된 범위를 끝까지 수집했다(0건 포함).
	 *
	 * @param evidence 완료 증거(받은 건수, 마지막 기간·쪽 등). completion_evidence_json에 남는다
	 */
	record Completed(Map<String, Object> evidence) implements Outcome {
	}

	/**
	 * 수집하지 못했다.
	 *
	 * @param retryable 다시 시도하면 될 수 있는 실패(시간 초과·일시 장애)
	 */
	record Failed(String errorCode, String errorMessage, boolean retryable) implements Outcome {
	}

	/**
	 * 점유를 잃어 멈췄다. 상태를 바꾸지 않는다(다른 작업자가 이어서 한다).
	 */
	record LeaseLost() implements Outcome {
	}
}
