package a509.sai42.auth.verification;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import a509.sai42.auth.verification.VerificationCodeSender.VerificationMailException;

/**
 * 비밀번호 재설정 메일을 요청 밖에서 보내고, 보내지 못하면 코드만 무효화한다(응답에는 드러내지 않음).
 */
class VerificationMailDispatcherTest {

	private final AtomicInteger sent = new AtomicInteger();
	private final AtomicInteger invalidated = new AtomicInteger();

	@Test
	void 실행기에_넘기고_바로_돌아오며_발송은_실행기에서_한다() {
		List<Runnable> queued = new ArrayList<>();
		VerificationMailDispatcher dispatcher = new VerificationMailDispatcher(queued::add);

		dispatcher.dispatch(ChallengePurpose.PASSWORD_RESET, UUID.randomUUID(), sent::incrementAndGet,
			invalidated::incrementAndGet);

		assertThat(sent).hasValue(0);
		queued.forEach(Runnable::run);
		assertThat(sent).hasValue(1);
		assertThat(invalidated).hasValue(0);
	}

	@Test
	void 발송이_실패하면_코드를_무효화한다() {
		VerificationMailDispatcher dispatcher = new VerificationMailDispatcher(Runnable::run);

		dispatcher.dispatch(ChallengePurpose.PASSWORD_RESET, UUID.randomUUID(), () -> {
			throw new VerificationMailException("발송 실패", null);
		}, invalidated::incrementAndGet);

		assertThat(invalidated).hasValue(1);
	}

	@Test
	void 대기열이_가득_차_거절되면_코드를_무효화한다() {
		VerificationMailDispatcher dispatcher = new VerificationMailDispatcher(task -> {
			throw new RejectedExecutionException("full");
		});

		dispatcher.dispatch(ChallengePurpose.PASSWORD_RESET, UUID.randomUUID(), sent::incrementAndGet,
			invalidated::incrementAndGet);

		assertThat(sent).hasValue(0);
		assertThat(invalidated).hasValue(1);
	}

	@Test
	void 무효화가_실패해도_예외를_밖으로_내지_않는다() {
		VerificationMailDispatcher dispatcher = new VerificationMailDispatcher(task -> {
			throw new RejectedExecutionException("shutting down");
		});

		dispatcher.dispatch(ChallengePurpose.PASSWORD_RESET, UUID.randomUUID(), sent::incrementAndGet, () -> {
			invalidated.incrementAndGet();
			throw new IllegalStateException("DB 연결 닫힘");
		});

		assertThat(invalidated).hasValue(1);
	}

	@Test
	void 실제_실행기로도_보낸다() throws Exception {
		VerificationMailDispatcher dispatcher = new VerificationMailDispatcher(true);
		try {
			CountDownLatch done = new CountDownLatch(1);
			dispatcher.dispatch(ChallengePurpose.PASSWORD_RESET, UUID.randomUUID(), done::countDown,
				invalidated::incrementAndGet);
			assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
		} finally {
			dispatcher.shutdown();
		}
	}
}
