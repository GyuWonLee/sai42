package a509.sai42.analysis.taskfit.integration;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.springframework.web.client.ResourceAccessException;

/**
 * 9.6 호출 한 번의 전체 제한(인프라 11-11): 연결·요청 송신·응답 수신을 모두 포함해 이 시간 안에 끝나지 않으면 기다림을 멈추고
 * {@link ResourceAccessException}(연결 실패와 같은 취급)을 던진다. 재시도하지 않는다. 연결·읽기 timeout은 따로 걸어 두어
 * 멈춘 호출 스레드도 결국 풀린다.
 */
final class CallDeadline {

	private static final ExecutorService CALLS = Executors.newVirtualThreadPerTaskExecutor();

	private final Duration limit;

	CallDeadline(Duration limit) {
		if (limit == null || limit.isZero() || limit.isNegative()) throw new IllegalArgumentException("call deadline");
		this.limit = limit;
	}

	<T> T call(Supplier<T> exchange) {
		Future<T> future = CALLS.submit(exchange::get);
		try {
			return future.get(limit.toMillis(), TimeUnit.MILLISECONDS);
		} catch (TimeoutException ex) {
			future.cancel(true);
			throw new ResourceAccessException("Call exceeded its total deadline of " + limit.toMillis() + " ms");
		} catch (InterruptedException ex) {
			future.cancel(true);
			Thread.currentThread().interrupt();
			throw new ResourceAccessException("Call was interrupted");
		} catch (CancellationException ex) {
			throw new ResourceAccessException("Call was cancelled");
		} catch (ExecutionException ex) {
			if (ex.getCause() instanceof RuntimeException runtime) throw runtime;
			if (ex.getCause() instanceof Error error) throw error;
			throw new IllegalStateException(ex.getCause());
		}
	}
}
