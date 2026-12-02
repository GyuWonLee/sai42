package a509.sai42.user.notification;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.common.response.ErrorBody.FieldErrorDetail;
import a509.sai42.company.api.ServiceRole;
import a509.sai42.user.User;
import a509.sai42.user.UserRepository;
import a509.sai42.user.notification.NotificationPreferenceRepository.Preferences;
import a509.sai42.user.policy.PolicyConsentService;
import a509.sai42.user.policy.PolicyConsentService.EmailConsent;
import tools.jackson.databind.JsonNode;

/**
 * 알림 수신 설정 조회·변경(NTF-001, API 6.22). 로그인한 활성 계정이면 기업 연결과 관계없이 쓸 수 있고 서비스 운영자는 쓰지 않는다.
 * 설정은 이메일 수신 동의를 대신하지 않으며, 이 기능만으로는 메일을 보내지 않는다(동의·발송은 별도 기능).
 */
@Service
public class NotificationPreferenceService {

	static final LocalTime EARLIEST = LocalTime.of(6, 0);
	static final LocalTime LATEST = LocalTime.of(22, 0);
	static final int MAX_DAYS = 30;
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

	private final UserRepository users;
	private final NotificationPreferenceRepository preferences;
	private final PolicyConsentService policyConsents;

	NotificationPreferenceService(UserRepository users, NotificationPreferenceRepository preferences,
		PolicyConsentService policyConsents) {
		this.users = users;
		this.preferences = preferences;
		this.policyConsents = policyConsents;
	}

	/**
	 * 아직 바꾼 적이 없으면 기본값(모두 꺼짐, 09:00, 3일, version 0).
	 *
	 * @throws BusinessException 401(로그인·활성 계정 아님), 403 ROLE_NOT_ALLOWED(서비스 운영자)
	 */
	@Transactional(readOnly = true)
	public View get(UUID userId) {
		requireUser(userId);
		return View.of(preferences.find(userId).orElse(Preferences.DEFAULTS),
			policyConsents.emailNotificationConsent(userId));
	}

	/**
	 * 보낸 칸만 바꾼다. 처음 바꿀 때 행을 만든다(version 0으로 보냄).
	 *
	 * @throws BusinessException 401, 403 ROLE_NOT_ALLOWED, 412 VERSION_CONFLICT(version 다름·동시에 처음 만들기),
	 *                           422 VALIDATION_ERROR(바꿀 칸 없음, 시각 30분 단위 06:00~22:00 아님, 일수 0~30 정수 아님,
	 *                           version 0 이상 정수 아님)
	 */
	@Transactional
	public View update(UUID userId, Change change) {
		requireUser(userId);
		Valid valid = validate(change);
		Preferences current = preferences.find(userId).orElse(Preferences.DEFAULTS);
		if (current.version() != valid.version()) {
			throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
		}
		Preferences next = new Preferences(
			change.morningDigestEnabled() != null ? change.morningDigestEnabled() : current.morningDigestEnabled(),
			change.deadlineAlertEnabled() != null ? change.deadlineAlertEnabled() : current.deadlineAlertEnabled(),
			change.noticeCorrectionEnabled() != null ? change.noticeCorrectionEnabled()
				: current.noticeCorrectionEnabled(),
			valid.sendTime() != null ? valid.sendTime() : current.morningSendTime(),
			valid.deadlineDaysBefore() != null ? valid.deadlineDaysBefore() : current.deadlineDaysBefore(),
			current.version() + 1);
		boolean saved = current.version() == 0 ? preferences.insert(userId, next)
			: preferences.update(userId, next, current.version());
		if (!saved) {
			throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
		}
		return View.of(next, policyConsents.emailNotificationConsent(userId));
	}

	/**
	 * 알림 메일 수신 동의·철회(6.22). 설정과 따로 받는다(설정 version과 관계없음). 이미 같은 상태면 그대로 준다.
	 *
	 * @throws BusinessException 401, 403 ROLE_NOT_ALLOWED, 422 VALIDATION_ERROR(agreed 없음, 동의인데 버전 없음),
	 *                           422 POLICY_VERSION_OUTDATED
	 */
	public EmailConsent changeEmailConsent(UUID userId, EmailConsentChange change) {
		requireUser(userId);
		if (change.agreed() == null) {
			throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
				List.of(new FieldErrorDetail("agreed", "동의 여부를 보내 주세요.")));
		}
		return policyConsents.changeEmailNotificationConsent(userId, change.agreed(), change.policyDocumentVersionId());
	}

	private void requireUser(UUID userId) {
		User user = users.findById(userId).filter(User::isActive)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.AUTHENTICATION_REQUIRED));
		if (user.getServiceRole() == ServiceRole.OPERATOR) {
			throw new BusinessException(CommonErrorCode.ROLE_NOT_ALLOWED);
		}
	}

	// 바꿀 칸·version·시각·일수를 검사하고 읽은 값을 돌려준다. 일수·version은 JSON 정수만 받는다(소수를 잘라 받지 않음)
	private static Valid validate(Change change) {
		List<FieldErrorDetail> errors = new ArrayList<>();
		Long version = null;
		if (absent(change.version())) {
			errors.add(new FieldErrorDetail("version", "version을 보내 주세요."));
		} else if (!change.version().isIntegralNumber() || !change.version().canConvertToLong()
			|| change.version().longValue() < 0) {
			errors.add(new FieldErrorDetail("version", "version은 0 이상의 정수입니다."));
		} else {
			version = change.version().longValue();
		}
		if (change.morningDigestEnabled() == null && change.deadlineAlertEnabled() == null
			&& change.noticeCorrectionEnabled() == null && change.morningSendTime() == null
			&& absent(change.deadlineDaysBefore())) {
			errors.add(new FieldErrorDetail("body", "바꿀 설정을 하나 이상 보내 주세요."));
		}
		LocalTime sendTime = null;
		if (change.morningSendTime() != null) {
			sendTime = parseTime(change.morningSendTime());
			if (sendTime == null || sendTime.isBefore(EARLIEST) || sendTime.isAfter(LATEST)
				|| sendTime.getMinute() % 30 != 0) {
				errors.add(new FieldErrorDetail("morningSendTime", "06:00~22:00 사이 30분 단위(HH:mm)로 골라 주세요."));
			}
		}
		Integer days = null;
		if (!absent(change.deadlineDaysBefore())) {
			JsonNode value = change.deadlineDaysBefore();
			if (!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue() < 0
				|| value.intValue() > MAX_DAYS) {
				errors.add(new FieldErrorDetail("deadlineDaysBefore", "0~30 사이 정수로 골라 주세요."));
			} else {
				days = value.intValue();
			}
		}
		if (!errors.isEmpty()) {
			throw new BusinessException(CommonErrorCode.VALIDATION_ERROR, CommonErrorCode.VALIDATION_ERROR.message(),
				errors);
		}
		return new Valid(sendTime, days, version);
	}

	private static boolean absent(JsonNode value) {
		return value == null || value.isNull();
	}

	private record Valid(LocalTime sendTime, Integer deadlineDaysBefore, Long version) {
	}

	private static LocalTime parseTime(String value) {
		try {
			return LocalTime.parse(value, TIME);
		} catch (DateTimeParseException e) {
			return null;
		}
	}

	/**
	 * 바꿀 칸만(null이면 그대로). version은 조회 응답 값(아직 바꾼 적 없으면 0).
	 *
	 * @param morningSendTime    "HH:mm"
	 * @param deadlineDaysBefore JSON 정수(0~30). 소수·문자열은 422(정수 칸으로 바로 받으면 30.9가 30으로 잘린다)
	 * @param version            JSON 정수(0 이상). 소수·문자열은 422
	 */
	public record Change(Boolean morningDigestEnabled, Boolean deadlineAlertEnabled, Boolean noticeCorrectionEnabled,
						 String morningSendTime, JsonNode deadlineDaysBefore, JsonNode version) {
	}

	/**
	 * @param morningSendTime 아침 요약 발송 시각 "HH:mm"(06:00~22:00, 30분 단위)
	 * @param version         다음 변경 때 그대로 보낸다. 아직 바꾼 적 없으면 0
	 * @param emailConsent    알림 메일 수신 동의 상태. 동의가 없으면 설정이 켜져 있어도 메일을 보내지 않는다(NTF-001)
	 */
	public record View(boolean morningDigestEnabled, boolean deadlineAlertEnabled, boolean noticeCorrectionEnabled,
					   String morningSendTime, int deadlineDaysBefore, long version, EmailConsent emailConsent) {

		static View of(Preferences value, EmailConsent emailConsent) {
			return new View(value.morningDigestEnabled(), value.deadlineAlertEnabled(), value.noticeCorrectionEnabled(),
				value.morningSendTime().format(TIME), value.deadlineDaysBefore(), value.version(), emailConsent);
		}
	}

	/**
	 * @param agreed                  true 동의, false 철회
	 * @param policyDocumentVersionId 동의할 때 지금 적용 중인 알림 메일 약관 버전(조회 응답 currentPolicyDocumentVersionId)
	 */
	public record EmailConsentChange(Boolean agreed, UUID policyDocumentVersionId) {
	}
}
