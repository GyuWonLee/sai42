package a509.sai42.user.notification.delivery;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import a509.sai42.notice.status.NoticeStatus;
import a509.sai42.recommendation.dto.response.RecommendationCardResponse;
import a509.sai42.user.notification.delivery.NotificationDeliveryRepository.Claimed;
import a509.sai42.user.notification.delivery.NotificationDeliveryRepository.RecipientState;
import a509.sai42.user.notification.delivery.NotificationMailer.Mail;
import a509.sai42.user.notification.delivery.NotificationTargetReader.Digest;
import a509.sai42.user.notification.delivery.NotificationTargetReader.Source;
import a509.sai42.user.notification.delivery.NotificationTargetReader.TrackedNotice;
import a509.sai42.user.policy.PolicyConsentService;
import tools.jackson.databind.json.JsonMapper;

/**
 * 발송 직전 재확인과 메일 본문(NTF-002). 같은 사람·같은 종류의 행 묶음을 받아, 지금도 보내도 되는 행만 한 통으로 만들고 나머지는
 * 취소 사유를 붙인다. 본문 데이터는 지금 다시 읽는다(예약 때 payload는 ID·버전만).
 * <ul>
 *   <li>공통: 활성 계정, 운영자 아님, 수신 동의({@link a509.sai42.user.policy.PolicyConsentService#emailNotificationConsent}와 같은 판단), 그 종류 설정 켬</li>
 *   <li>아침 요약: 같은 기업에 연결돼 있고 지금 노출되는 추천이 있음(지금 상위 몇 개와 개수로 보낸다)</li>
 *   <li>마감·정정: 지금도 저장 중이거나 현재 기업의 활성 준비 공고(중단 제외), 숨기지 않음, 취소 아님. 마감은 마감 전이고 마감 시각이 그대로, 정정은 그
 *       버전이 지금 버전</li>
 * </ul>
 */
@Component
class NotificationComposer {

	private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
		.withZone(NotificationPlanner.SEOUL);
	// 화면(맞춤 공고)과 같은 그룹 표시명(API 3.14)
	private static final Map<String, String> GROUP_LABELS = Map.of(
		"PRIORITY_REVIEW", "우선 검토",
		"FIT_REVIEW", "과업 검토 필요",
		"CHECK_BEFORE_REVIEW", "자격 확인 필요",
		"ENRICHMENT_REQUIRED", "정보 보완 필요");

	private final NotificationDeliveryRepository deliveries;
	private final NotificationTargetReader targets;
	private final PolicyConsentService policyConsents;
	private final NotificationTemplates templates;
	private final NotificationDeliveryProperties properties;
	private final JsonMapper jsonMapper;

	NotificationComposer(NotificationDeliveryRepository deliveries, NotificationTargetReader targets,
		PolicyConsentService policyConsents, NotificationTemplates templates, NotificationDeliveryProperties properties,
		JsonMapper jsonMapper) {
		this.deliveries = deliveries;
		this.targets = targets;
		this.policyConsents = policyConsents;
		this.templates = templates;
		this.properties = properties;
		this.jsonMapper = jsonMapper;
	}

	/**
	 * @param group 같은 사용자·같은 종류의 발송 중 행
	 */
	Composition compose(List<Claimed> group, Instant now) {
		Claimed first = group.getFirst();
		UUID userId = first.userId();
		NotificationType type = first.type();
		RecipientState recipient = deliveries.findRecipientState(userId).orElse(null);
		String blocked = recipient == null || !recipient.active() || recipient.operator() ? "ACCOUNT_NOT_ACTIVE"
			: !policyConsents.emailNotificationConsent(userId).agreed() ? "CONSENT_WITHDRAWN"
			: !recipient.enabled(type) ? "SETTING_OFF" : null;
		if (blocked != null) {
			return Composition.cancelAll(group, blocked);
		}
		return switch (type) {
			case MORNING_DIGEST -> digest(group, recipient, now);
			case DEADLINE_ALERT, NOTICE_CORRECTION -> trackedNotices(group, recipient, now);
		};
	}

	private Composition digest(List<Claimed> group, RecipientState recipient, Instant now) {
		Claimed row = group.getFirst();
		Digest digest = targets.digest(row.userId(), properties.digestTopCount()).orElse(null);
		if (digest == null) {
			return Composition.cancelAll(group, "NO_RECOMMENDATIONS");
		}
		if (!digest.companyId().equals(row.companyId())) {
			return Composition.cancelAll(group, "COMPANY_CHANGED");
		}
		LocalDate today = now.atZone(NotificationPlanner.SEOUL).toLocalDate();
		List<Map<String, Object>> items = digest.top().stream().map(card -> digestItem(card, today)).toList();
		String total = digest.total() + "건";
		Map<String, Object> model = common(recipient);
		model.put("companyName", deliveries.companyName(row.companyId()).orElse("우리 기업"));
		model.put("baseTime", DATE_TIME.format(now));
		model.put("items", items);
		model.put("totalCount", total);
		model.put("recommendationsUrl", link(properties.links().recommendations(), null));
		String subject = "[사이42] 오늘의 맞춤 공고 " + total;
		return new Composition(mail(recipient, NotificationType.MORNING_DIGEST, subject, model), group, Map.of());
	}

	private Map<String, Object> digestItem(RecommendationCardResponse card, LocalDate today) {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("title", card.title());
		item.put("organization", card.organization());
		item.put("group", GROUP_LABELS.getOrDefault(card.group(), card.group()));
		Instant deadline = card.representativeDeadline() == null ? null : card.representativeDeadline().at();
		putDeadline(item, deadline, today);
		item.put("reason", card.representativeReason());
		item.put("url", link(properties.links().notice(), detailNoticeId(card)));
		return item;
	}

	private Composition trackedNotices(List<Claimed> group, RecipientState recipient, Instant now) {
		Map<UUID, TrackedNotice> tracked = targets.tracked(group.getFirst().userId()).stream()
			.collect(Collectors.toMap(TrackedNotice::noticeId, Function.identity(), (a, b) -> a));
		boolean deadlines = group.getFirst().type() == NotificationType.DEADLINE_ALERT;
		LocalDate today = now.atZone(NotificationPlanner.SEOUL).toLocalDate();
		List<Claimed> included = new ArrayList<>();
		Map<String, List<UUID>> cancelled = new HashMap<>();
		List<Map<String, Object>> items = new ArrayList<>();
		for (Claimed row : group) {
			TrackedNotice notice = tracked.get(row.opportunityId());
			String reason = notice == null || !notice.companyId().equals(row.companyId()) ? "NOT_TRACKED"
				: notice.hidden() ? "NOTICE_HIDDEN"
				: notice.status() == NoticeStatus.CANCELLED ? "NOTICE_CANCELLED"
				: deadlines ? deadlineBlock(row, notice, now)
				: !row.revisionId().equals(notice.versionId()) ? "SUPERSEDED" : null;
			if (reason != null) {
				cancelled.computeIfAbsent(reason, r -> new ArrayList<>()).add(row.id());
				continue;
			}
			included.add(row);
			items.add(noticeItem(notice, !deadlines, today));
		}
		if (included.isEmpty()) {
			return new Composition(null, List.of(), cancelled);
		}
		Map<String, Object> model = common(recipient);
		model.put("items", items);
		model.put("count", items.size());
		String subject = deadlines ? "[사이42] 마감이 다가온 공고 " + items.size() + "건"
			: "[사이42] 공고가 정정되었습니다 " + items.size() + "건";
		NotificationType type = deadlines ? NotificationType.DEADLINE_ALERT : NotificationType.NOTICE_CORRECTION;
		return new Composition(mail(recipient, type, subject, model), included, cancelled);
	}

	// 마감 알림: 지금도 진행 중이고, 마감 전이며, 예약 때와 마감 시각이 같아야 한다(바뀌었으면 새 알림이 따로 생긴다)
	private String deadlineBlock(Claimed row, TrackedNotice notice, Instant now) {
		if (notice.status() != NoticeStatus.OPEN || notice.deadlineAt() == null || !now.isBefore(notice.deadlineAt())) {
			return "DEADLINE_PASSED";
		}
		String planned = jsonMapper.readTree(row.payloadJson()).path("deadlineAt").asString(null);
		try {
			return planned != null && Instant.parse(planned).equals(notice.deadlineAt()) ? null : "DEADLINE_CHANGED";
		} catch (DateTimeParseException e) {
			return "DEADLINE_CHANGED";
		}
	}

	private Map<String, Object> noticeItem(TrackedNotice notice, boolean correction, LocalDate today) {
		Map<String, Object> item = new LinkedHashMap<>();
		item.put("title", notice.title());
		item.put("noticeNo", notice.noticeNo());
		putDeadline(item, notice.deadlineAt(), today);
		item.put("source", sourceLabel(notice.sources()));
		if (notice.progress() != null) {
			item.put("progress", "필수 " + notice.progress().completedRequired() + "/" + notice.progress().required());
		}
		if (correction) {
			item.put("correctionOrder", correctionOrder(notice.currentOrder()));
			if (notice.finalizedAt() != null) {
				item.put("correctedAt", DATE_TIME.format(notice.finalizedAt()));
			}
		}
		item.put("url", link(properties.links().notice(), notice.noticeId()));
		return item;
	}

	private static void putDeadline(Map<String, Object> item, Instant deadline, LocalDate today) {
		if (deadline == null) {
			item.put("deadline", "마감 미정");
			return;
		}
		long days = ChronoUnit.DAYS.between(today, deadline.atZone(NotificationPlanner.SEOUL).toLocalDate());
		item.put("deadline", DATE_TIME.format(deadline));
		item.put("dDay", days <= 0 ? "오늘 마감" : "D-" + days);
	}

	private static String sourceLabel(Set<Source> sources) {
		if (sources.size() > 1) {
			return "저장·준비 공고";
		}
		return sources.contains(Source.PREPARATION) ? "준비 공고" : "저장 공고";
	}

	// 나라장터 공고 차수("002" 등)가 숫자면 "2차 정정"
	private static String correctionOrder(String sourceNoticeOrder) {
		if (sourceNoticeOrder != null && !sourceNoticeOrder.isEmpty()
			&& sourceNoticeOrder.chars().allMatch(Character::isDigit)) {
			int order = Integer.parseInt(sourceNoticeOrder);
			if (order > 0) {
				return order + "차 정정";
			}
		}
		return "정정";
	}

	private Map<String, Object> common(RecipientState recipient) {
		Map<String, Object> model = new HashMap<>();
		model.put("recipientName", recipient.displayName());
		model.put("homeUrl", link("/", null));
		model.put("settingsUrl", link(properties.links().settings(), null));
		return model;
	}

	private Mail mail(RecipientState recipient, NotificationType type, String subject, Map<String, Object> model) {
		return new Mail(recipient.email(), subject, templates.text(type, model), templates.html(type, model));
	}

	/** 공고 상세는 공고(ANNOUNCEMENT) ID만 받는다. 추천 카드의 noticeId는 신청 단위 ID라 소속 공고 ID를 우선한다. */
	static UUID detailNoticeId(RecommendationCardResponse card) {
		return card.parentNoticeId() != null ? card.parentNoticeId() : card.noticeId();
	}

	private String link(String path, UUID noticeId) {
		String resolved = noticeId == null ? path : path.replace("{noticeId}", noticeId.toString());
		return properties.frontendBaseUrl() + resolved;
	}

	/**
	 * @param mail      보낼 메일. 보낼 행이 없으면 null
	 * @param included  이 메일에 담긴 행
	 * @param cancelled 취소 사유별 행
	 */
	record Composition(Mail mail, List<Claimed> included, Map<String, List<UUID>> cancelled) {

		static Composition cancelAll(List<Claimed> group, String reason) {
			return new Composition(null, List.of(), Map.of(reason, group.stream().map(Claimed::id).toList()));
		}
	}
}
