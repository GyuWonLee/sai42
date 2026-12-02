package a509.sai42.auth.verification;

import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;

import a509.sai42.auth.verification.VerificationCodeSender.VerificationMailException;
import jakarta.annotation.PreDestroy;

/**
 * 비밀번호 재설정 메일을 요청 밖에서 보낸다(API 6.19B). 활성 계정에만 메일을 보내므로, 요청 안에서 보내면 응답 시간과 메일
 * 실패로 가입 여부가 드러난다. 그래서 발송을 전용 실행기에 넘기고 응답은 바로 준다.
 * <ul>
 *   <li>발송 실패·실행기 큐 거절: 그 코드를 무효화하고 경고 로그만 남긴다(응답은 같고 사용자는 재발송한다)</li>
 *   <li>{@code sai42.auth.email-verification.async-mail=false}(test 프로필)면 호출한 스레드에서 바로 보낸다(시험이 결과를 바로 확인)</li>
 * </ul>
 * 스프링 공용 실행기 빈을 대신하지 않도록 빈으로 노출하지 않고 이 안에서만 쓴다.
 */
@Component
class VerificationMailDispatcher {

	private static final Logger log = LoggerFactory.getLogger(VerificationMailDispatcher.class);

	// 메일은 드물고 짧다. 스레드 2개, 대기 100건을 넘으면 거절(코드 무효화)
	private static final int THREADS = 2;
	private static final int QUEUE = 100;

	private final Executor executor;
	private final ThreadPoolTaskExecutor pool;

	@Autowired
	VerificationMailDispatcher(@Value("${sai42.auth.email-verification.async-mail:true}") boolean async) {
		this.pool = async ? newPool() : null;
		this.executor = async ? pool : Runnable::run;
	}

	// 시험용: 실행기를 직접 넣는다
	VerificationMailDispatcher(Executor executor) {
		this.pool = null;
		this.executor = executor;
	}

	/**
	 * @param send      메일 보내기(실패는 VerificationMailException)
	 * @param onFailure 보내지 못했을 때 코드 무효화(실행기 스레드에서 실행될 수 있다)
	 */
	void dispatch(ChallengePurpose purpose, UUID challengeId, Runnable send, Runnable onFailure) {
		try {
			executor.execute(() -> {
				try {
					send.run();
				} catch (VerificationMailException e) {
					// 인증 코드·이메일은 로그에 남기지 않는다
					log.warn("인증 메일 발송 실패 purpose={} challengeId={} cause={}", purpose, challengeId,
						e.getCause() == null ? "NOT_CONFIGURED" : e.getCause().getClass().getSimpleName());
					invalidateQuietly(onFailure, challengeId);
				}
			});
		} catch (RejectedExecutionException e) {
			log.warn("인증 메일 발송 대기열이 가득 차 보내지 못함 purpose={} challengeId={}", purpose, challengeId);
			invalidateQuietly(onFailure, challengeId);
		}
	}

	// 서버 종료 중 등으로 무효화가 실패해도 예외를 밖으로 내지 않는다(요청이 실패하면 응답이 달라져 가입 여부가 드러난다).
	// 무효화하지 못한 코드도 5분 뒤 만료되고, 메일이 가지 않아 아무도 모른다
	private static void invalidateQuietly(Runnable onFailure, UUID challengeId) {
		try {
			onFailure.run();
		} catch (RuntimeException e) {
			log.warn("보내지 못한 인증 코드 무효화 실패(5분 뒤 만료) challengeId={} cause={}", challengeId,
				e.getClass().getSimpleName());
		}
	}

	@PreDestroy
	void shutdown() {
		if (pool != null) {
			pool.shutdown();
		}
	}

	private static ThreadPoolTaskExecutor newPool() {
		ThreadPoolTaskExecutor pool = new ThreadPoolTaskExecutor();
		pool.setCorePoolSize(THREADS);
		pool.setMaxPoolSize(THREADS);
		pool.setQueueCapacity(QUEUE);
		pool.setThreadNamePrefix("verification-mail-");
		// 종료 때 이미 받은 메일은 잠깐 기다려 보낸다
		pool.setWaitForTasksToCompleteOnShutdown(true);
		pool.setAwaitTerminationSeconds(10);
		pool.initialize();
		return pool;
	}
}
