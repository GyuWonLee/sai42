package a509.sai42.user.notification.delivery;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.user.notification.delivery.NotificationComposer.Composition;
import a509.sai42.user.notification.delivery.NotificationDeliveryRepository.Claimed;
import a509.sai42.user.notification.delivery.NotificationMailer.Result;

/**
 * 알림 메일 발송(NTF-002, ERD 147). 주기마다 보낼 때가 된 대기 행을 사용자·종류 묶음 단위로 가져가(묶음 잠금 + SKIP LOCKED)
 * 한 통으로 보낸다.
 * <ul>
 *   <li>정정은 정정 알림 시간(기본 평일 09:00~18:00) 안에서만 가져간다. 밖이면 대기로 두고 다음 허용 시각에 보낸다</li>
 *   <li>보내기 직전 재확인에서 맞지 않는 행은 CANCELLED(사유)</li>
 *   <li>성공은 SENT. 메일 서버에 붙기 전 실패(연결·인증)와 본문 준비 중 오류는 다시 대기(최대 시도 수를 넘으면 FAILED)</li>
 *   <li>전송 중 오류와 선점 시간이 지난 발송 중 행은 보냈는지 모르므로 UNKNOWN으로 두고 다시 보내지 않는다</li>
 *   <li>하루 한 번 끝난 행 중 보관 기간이 지난 것을 지운다(UNKNOWN은 남김)</li>
 * </ul>
 * 스위치를 켰는데 메일 서버나 화면 주소 설정이 없으면 서버를 시작하지 않는다. 테스트는 {@link #runOnce(Instant)}를 직접 부른다.
 */
@Component
public class NotificationSender implements InitializingBean {

	private static final Logger log = LoggerFactory.getLogger(NotificationSender.class);

	private final NotificationDeliveryRepository deliveries;
	private final NotificationComposer composer;
	private final NotificationMailer mailer;
	private final NotificationDeliveryProperties properties;
	private final TransactionTemplate transactions;
	private final Clock clock;

	NotificationSender(NotificationDeliveryRepository deliveries, NotificationComposer composer,
		NotificationMailer mailer, NotificationDeliveryProperties properties, TransactionTemplate transactions,
		Clock clock) {
		this.deliveries = deliveries;
		this.composer = composer;
		this.mailer = mailer;
		this.properties = properties;
		this.transactions = transactions;
		this.clock = clock;
	}

	@Override
	public void afterPropertiesSet() {
		requireConfigured(properties, mailer.available());
	}

	/**
	 * 켰을 때만 검사한다(꺼져 있으면 아무것도 보내지 않으므로).
	 *
	 * @throws IllegalStateException 메일 서버(MAIL_HOST)나 화면 주소(FRONTEND_BASE_URL)가 없음
	 */
	static void requireConfigured(NotificationDeliveryProperties properties, boolean mailAvailable) {
		if (!properties.enabled()) {
			return;
		}
		if (!mailAvailable) {
			throw new IllegalStateException("알림 메일을 켰지만 메일 서버 설정(MAIL_HOST)이 없습니다.");
		}
		String base = properties.frontendBaseUrl();
		if (base == null || base.isBlank() || !base.startsWith("https://") && !base.startsWith("http://")
			|| base.endsWith("/")) {
			throw new IllegalStateException("알림 메일을 켰지만 화면 주소(FRONTEND_BASE_URL, http(s)://, 끝 / 없이)가 없습니다.");
		}
		if (properties.batchSize() < 1 || properties.maxAttempts() < 1 || !properties.lease().isPositive()
			|| !properties.retryBackoff().isPositive()) {
			throw new IllegalStateException("알림 메일 발송 설정(batch-size·max-attempts·lease·retry-backoff)은 0보다 커야 합니다.");
		}
	}

	@Scheduled(fixedDelayString = "${sai42.notification.delivery.send-interval:1m}")
	public void scheduled() {
		if (properties.enabled()) {
			runOnce(now());
		}
	}

	@Scheduled(cron = "0 30 4 * * *", zone = "Asia/Seoul")
	public void scheduledPurge() {
		if (properties.enabled()) {
			purge(now());
		}
	}

	/**
	 * @return 보낸 메일 수
	 */
	public int runOnce(Instant now) {
		int expired = deliveries.markExpiredSendingUnknown(now);
		if (expired > 0) {
			log.warn("알림 메일 발송 중 선점 시간이 지나 확인 불가(UNKNOWN)로 둠 count={}", expired);
		}
		Instant startedAt = clock.instant();
		UUID token = UUID.randomUUID();
		// 정정은 정정 알림 시간 안에서만 보낸다(대기·재시도 중에 시간이 지나면 다음 허용 시각까지 그대로 둔다)
		boolean corrections = properties.correctionHours().contains(now.atZone(NotificationPlanner.SEOUL));
		List<Claimed> claimed = transactions.execute(status -> deliveries.claimDue(now, token,
			now.plus(properties.lease()), properties.batchSize(), corrections));
		int sent = 0;
		for (List<Claimed> group : groups(claimed)) {
			sent += deliver(group, token, now, startedAt);
		}
		return sent;
	}

	public int purge(Instant now) {
		return deliveries.purgeFinishedBefore(now.minus(properties.retention()));
	}

	/**
	 * 보내기 전 단계(재확인·본문 준비·취소 기록)와 보낸 뒤 단계(결과 기록)를 나눈다. 보내기 전 실패만 다시 대기로 돌린다. 보낸 뒤 결과
	 * 기록이 실패하면 다시 대기로 돌리지 않고 발송 중으로 둔다(선점 시간이 지나면 확인 불가가 되어 다시 보내지 않음).
	 *
	 * @return 보낸 메일 수(0 또는 1)
	 */
	private int deliver(List<Claimed> group, UUID token, Instant now, Instant startedAt) {
		Composition composition;
		try {
			composition = composer.compose(group, now);
			composition.cancelled().forEach((reason, ids) -> deliveries.finish(ids, token, DeliveryStatus.CANCELLED,
				reason));
		} catch (RuntimeException e) {
			// 보내기 전 실패(다른 팀 조회 장애 등): 다시 대기
			String error = errorCode(e);
			log.warn("알림 메일 준비 실패(다시 대기) userId={} type={} error={}", group.getFirst().userId(),
				group.getFirst().type(), error);
			try {
				retryOrFail(group, token, error, now);
			} catch (RuntimeException recordFailure) {
				log.warn("알림 메일 재대기 기록 실패(선점 시간 뒤 확인 불가) error={}", errorCode(recordFailure));
			}
			return 0;
		}
		if (composition.mail() == null) {
			return 0;
		}
		// 선점 뒤 앞 묶음 처리·본문 준비로 시간이 흘렀을 수 있다: 정정은 보내기 직전에 시간을 다시 본다
		Instant sendingAt = now.plus(Duration.between(startedAt, clock.instant()));
		if (group.getFirst().type() == NotificationType.NOTICE_CORRECTION
			&& !properties.correctionHours().contains(sendingAt.atZone(NotificationPlanner.SEOUL))) {
			try {
				deliveries.deferWithoutAttempt(ids(composition.included()), token, "OUTSIDE_CORRECTION_HOURS");
			} catch (RuntimeException e) {
				log.warn("정정 알림 대기 되돌리기 실패(선점 시간 뒤 확인 불가) error={}", errorCode(e));
			}
			return 0;
		}
		Result result;
		try {
			result = mailer.send(composition.mail());
		} catch (RuntimeException e) {
			// 메일 라이브러리 밖의 예외: 보냈는지 알 수 없다
			result = new Result(NotificationMailer.Outcome.UNKNOWN, null, errorCode(e));
		}
		try {
			record(composition.included(), result, group, token, now);
		} catch (RuntimeException e) {
			log.warn("알림 메일 발송 뒤 결과 기록 실패(다시 보내지 않음, 선점 시간 뒤 확인 불가) userId={} type={} outcome={} error={}",
				group.getFirst().userId(), group.getFirst().type(), result.outcome(), errorCode(e));
		}
		return result.outcome() == NotificationMailer.Outcome.SENT ? 1 : 0;
	}

	private void record(List<Claimed> included, Result result, List<Claimed> group, UUID token, Instant now) {
		List<UUID> ids = ids(included);
		switch (result.outcome()) {
			case SENT -> deliveries.markSent(ids, token, now, result.messageId());
			case RETRYABLE -> retryOrFail(included, token, result.error(), now);
			case FAILED -> deliveries.finish(ids, token, DeliveryStatus.FAILED, result.error());
			case UNKNOWN -> {
				log.warn("알림 메일 전송 중 오류(확인 불가, 다시 보내지 않음) userId={} type={} error={}",
					group.getFirst().userId(), group.getFirst().type(), result.error());
				deliveries.finish(ids, token, DeliveryStatus.UNKNOWN, result.error());
			}
		}
	}

	private static String errorCode(RuntimeException e) {
		return e instanceof BusinessException business ? business.getErrorCode().code() : e.getClass().getSimpleName();
	}

	// 보내지 않은 실패: 최대 시도 수 안이면 다시 대기, 넘으면 FAILED
	private void retryOrFail(List<Claimed> rows, UUID token, String error, Instant now) {
		// 한도에 닿은 행만 끝낸다(같은 묶음의 새 행은 다시 대기)
		List<UUID> exhausted = rows.stream().filter(row -> row.attemptCount() >= properties.maxAttempts())
			.map(Claimed::id).toList();
		List<UUID> retry = rows.stream().filter(row -> row.attemptCount() < properties.maxAttempts())
			.map(Claimed::id).toList();
		if (!exhausted.isEmpty()) {
			deliveries.finish(exhausted, token, DeliveryStatus.FAILED, error);
		}
		if (!retry.isEmpty()) {
			deliveries.requeue(retry, token, error, now.plus(properties.retryBackoff()));
		}
	}

	private static List<UUID> ids(List<Claimed> rows) {
		return rows.stream().map(Claimed::id).toList();
	}

	// 같은 사람·같은 종류는 한 통
	private static List<List<Claimed>> groups(List<Claimed> claimed) {
		Map<String, List<Claimed>> byRecipient = new LinkedHashMap<>();
		for (Claimed row : claimed) {
			byRecipient.computeIfAbsent(row.userId() + ":" + row.type(), key -> new ArrayList<>()).add(row);
		}
		return new ArrayList<>(byRecipient.values());
	}

	private Instant now() {
		return clock.instant().truncatedTo(ChronoUnit.MICROS);
	}
}
