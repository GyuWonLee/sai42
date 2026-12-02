package a509.sai42.user.notification;

import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import a509.sai42.common.response.ApiResponse;
import a509.sai42.common.security.CurrentUser;
import a509.sai42.user.notification.NotificationPreferenceService.Change;
import a509.sai42.user.notification.NotificationPreferenceService.EmailConsentChange;
import a509.sai42.user.notification.NotificationPreferenceService.View;
import a509.sai42.user.policy.PolicyConsentService.EmailConsent;

/**
 * 내 알림 수신 설정(API 명세 6.22, NTF-001). 로그인한 사용자(서비스 운영자 제외).
 */
@RestController
class NotificationPreferenceController {

	static final String PATH = "/api/v1/users/me/notification-preferences";

	private final NotificationPreferenceService preferences;

	NotificationPreferenceController(NotificationPreferenceService preferences) {
		this.preferences = preferences;
	}

	@GetMapping(PATH)
	ApiResponse<View> get(@CurrentUser UUID userId) {
		return ApiResponse.ok(preferences.get(userId));
	}

	/**
	 * 바꿀 칸만 보낸다. version은 조회 응답 값이며 그사이 바뀌었으면 412다.
	 */
	@PatchMapping(PATH)
	ApiResponse<View> update(@CurrentUser UUID userId, @RequestBody Change change) {
		return ApiResponse.ok(preferences.update(userId, change));
	}

	/**
	 * 알림 메일 수신 동의·철회. 이미 같은 상태면 이력을 남기지 않고 지금 상태를 준다.
	 */
	@PutMapping(PATH + "/email-consent")
	ApiResponse<EmailConsent> changeEmailConsent(@CurrentUser UUID userId, @RequestBody EmailConsentChange change) {
		return ApiResponse.ok(preferences.changeEmailConsent(userId, change));
	}
}
