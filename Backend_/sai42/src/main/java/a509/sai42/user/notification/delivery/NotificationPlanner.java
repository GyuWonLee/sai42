package a509.sai42.user.notification.delivery;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.notice.status.NoticeStatus;
import a509.sai42.user.notification.delivery.NotificationDeliveryRepository.Queued;
import a509.sai42.user.notification.delivery.NotificationDeliveryRepository.Recipient;
import a509.sai42.user.notification.delivery.NotificationTargetReader.Digest;
import a509.sai42.user.notification.delivery.NotificationTargetReader.TrackedNotice;
import a509.sai42.user.policy.PolicyConsentService;
import tools.jackson.databind.json.JsonMapper;

/**
 * 알림 예약(NTF-002, ERD 147). 서울 06:00~22:00 30분마다 받을 사람(설정 켬 + 수신 동의)을 골라 종류별 대상마다 대기 행을 만든다.
 * 발송과 발송 직전 재확인은 발송 작업이 한다. 같은 알림은 중복 방지 키로 한 번만 만든다.
 * <ul>
 *   <li>아침 요약: 고른 시각이 지났고 오늘 것이 없을 때. 추천이 없으면 취소로 남겨 그날은 다시 고르지 않는다. 시각을 놓쳤어도
 *       같은 날이면 따라잡는다</li>
 *   <li>마감 임박: 고른 시각이 지난 뒤, 마감 서울 날짜 - N일 &lt;= 오늘 &lt; 마감 시각인 진행 중 공고. 마감이 바뀌면 새 알림.
 *       숨긴 공고는 뺀다(마감·정정 모두)</li>
 *   <li>정정: 정정 알림 시간(기본 평일 09:00~18:00) 안의 매 실행. 지금 버전이 저장·준비 시작 뒤에 확정됐고 최근 기간 안인 정정
 *       공고. 버전마다 한 번. 시간 밖에서 생긴 정정은 다음 시작 시각에 만든다</li>
 * </ul>
 * 사용자 하나가 실패해도 나머지는 계속하고 다음 실행에서 다시 한다. 테스트는 {@link #planDue(Instant)}를 직접 부른다.
 */
@Component
@EnableConfigurationProperties(NotificationDeliveryProperties.class)
public class NotificationPlanner {

	static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
	private static final Logger log = LoggerFactory.getLogger(NotificationPlanner.class);

	private final NotificationDeliveryRepository deliveries;
	private final NotificationTargetReader targets;
	private final PolicyConsentService policyConsents;
	private final NotificationDeliveryProperties properties;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	NotificationPlanner(NotificationDeliveryRepository deliveries, NotificationTargetReader targets,
		PolicyConsentService policyConsents, NotificationDeliveryProperties properties, JsonMapper jsonMapper,
		Clock clock) {
		this.deliveries = deliveries;
		this.targets = targets;
		this.policyConsents = policyConsents;
		this.properties = properties;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	@Scheduled(cron = "${sai42.notification.delivery.plan-cron:0 0/30 6-22 * * *}", zone = "Asia/Seoul")
	public void scheduled() {
		if (properties.enabled()) {
			planDue(clock.instant().truncatedTo(ChronoUnit.MICROS));
		}
	}

	/**
	 * @return 새로 만든 대기 행 수
	 */
	public int planDue(Instant now) {
		int created = 0;
		for (Recipient recipient : deliveries.findRecipients()) {
			try {
				// 수신 동의는 판단 규칙을 한 곳(PolicyConsentService.emailNotificationConsent)에서만: 발송 직전 재확인도 같은 메서드를 쓴다
				if (policyConsents.emailNotificationConsent(recipient.userId()).agreed()) {
					created += planFor(recipient, now);
				}
			} catch (RuntimeException e) {
				String error = e instanceof BusinessException business ? business.getErrorCode().code()
					: e.getClass().getSimpleName();
				log.warn("알림 예약 실패(다음 실행에 다시) userId={} error={}", recipient.userId(), error);
			}
		}
		return created;
	}

	private int planFor(Recipient recipient, Instant now) {
		ZonedDateTime local = now.atZone(SEOUL);
		LocalDate today = local.toLocalDate();
		boolean morningReached = !local.toLocalTime().isBefore(recipient.morningSendTime());
		int created = 0;
		if (recipient.morningDigest() && morningReached) {
			// 추천 조회 장애가 같은 사용자의 마감·정정 예약을 막지 않게 따로 처리한다(요약은 다음 실행에 다시)
			try {
				created += planDigest(recipient.userId(), today, now);
			} catch (RuntimeException e) {
				String error = e instanceof BusinessException business ? business.getErrorCode().code()
					: e.getClass().getSimpleName();
				log.warn("아침 요약 예약 실패(다음 실행에 다시) userId={} error={}", recipient.userId(), error);
			}
		}
		boolean deadlines = recipient.deadlineAlert() && morningReached;
		boolean corrections = recipient.noticeCorrection() && properties.correctionHours().contains(local);
		if (deadlines || corrections) {
			List<TrackedNotice> tracked = targets.tracked(recipient.userId());
			if (deadlines) {
				created += planDeadlines(recipient, tracked, today, now);
			}
			if (corrections) {
				created += planCorrections(recipient.userId(), tracked, now);
			}
		}
		return created;
	}

	private int planDigest(UUID userId, LocalDate today, Instant now) {
		String key = NotificationType.MORNING_DIGEST + ":" + userId + ":" + today;
		if (deliveries.exists(key)) {
			return 0;
		}
		Digest digest = targets.digest(userId, properties.digestTopCount()).orElse(null);
		if (digest == null) {
			// 보낼 추천이 없음: 취소로 남겨 오늘은 추천을 다시 읽지 않는다(만든 대기 행 수에는 넣지 않음)
			deliveries.insert(new Queued(userId, null, null, null, NotificationType.MORNING_DIGEST, key),
				DeliveryStatus.CANCELLED, "NO_RECOMMENDATIONS", "{}", now);
			return 0;
		}
		Map<String, Object> payload = new LinkedHashMap<>();
		payload.put("notices", digest.top().stream().map(card -> ref(card.noticeId(), card.noticeVersionId())).toList());
		payload.put("totalCount", digest.total());
		return insert(new Queued(userId, digest.companyId(), null, null, NotificationType.MORNING_DIGEST, key), payload,
			now);
	}

	private int planDeadlines(Recipient recipient, List<TrackedNotice> tracked, LocalDate today, Instant now) {
		int created = 0;
		for (TrackedNotice notice : tracked) {
			Instant deadline = notice.deadlineAt();
			if (notice.hidden() || deadline == null || notice.status() != NoticeStatus.OPEN || !now.isBefore(deadline)) {
				continue;
			}
			LocalDate alertFrom = deadline.atZone(SEOUL).toLocalDate().minusDays(recipient.deadlineDaysBefore());
			if (today.isBefore(alertFrom)) {
				continue;
			}
			String key = NotificationType.DEADLINE_ALERT + ":" + recipient.userId() + ":" + notice.noticeId() + ":"
				+ deadline;
			Map<String, Object> payload = trackedRef(notice);
			payload.put("deadlineAt", deadline.toString());
			created += insert(new Queued(recipient.userId(), notice.companyId(), notice.noticeId(), notice.versionId(),
				NotificationType.DEADLINE_ALERT, key), payload, now);
		}
		return created;
	}

	private int planCorrections(UUID userId, List<TrackedNotice> tracked, Instant now) {
		Instant windowStart = now.minus(properties.correctionWindow());
		int created = 0;
		for (TrackedNotice notice : tracked) {
			if (notice.hidden() || !notice.corrected() || notice.versionId() == null) {
				continue;
			}
			Instant finalized = notice.finalizedAt();
			// 저장·준비 시작 전에 있던 정정과 오래된 정정은 알리지 않는다
			if (finalized == null || !finalized.isAfter(notice.since()) || finalized.isBefore(windowStart)) {
				continue;
			}
			String key = NotificationType.NOTICE_CORRECTION + ":" + userId + ":" + notice.versionId();
			created += insert(new Queued(userId, notice.companyId(), notice.noticeId(), notice.versionId(),
				NotificationType.NOTICE_CORRECTION, key), trackedRef(notice), now);
		}
		return created;
	}

	private int insert(Queued queued, Map<String, Object> payload, Instant now) {
		String json = jsonMapper.writeValueAsString(payload);
		return deliveries.insert(queued, DeliveryStatus.QUEUED, null, json, now) ? 1 : 0;
	}

	// payload는 ID·버전·출처만(본문은 발송할 때 다시 읽는다)
	private static Map<String, Object> ref(UUID noticeId, UUID versionId) {
		Map<String, Object> ref = new LinkedHashMap<>();
		ref.put("noticeId", noticeId);
		ref.put("noticeVersionId", versionId);
		return ref;
	}

	private static Map<String, Object> trackedRef(TrackedNotice notice) {
		Map<String, Object> ref = ref(notice.noticeId(), notice.versionId());
		ref.put("sources", notice.sources().stream().map(Enum::name).sorted().toList());
		return ref;
	}
}
