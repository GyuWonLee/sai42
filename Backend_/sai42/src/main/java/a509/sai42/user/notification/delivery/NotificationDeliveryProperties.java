package a509.sai42.user.notification.delivery;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalTime;
import java.time.ZonedDateTime;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 알림 메일 예약·발송(NTF-002, ERD 147). 기본값은 application.yml(sai42.notification.delivery).
 *
 * @param enabled          예약·발송 작업 스위치(NOTIFICATION_DELIVERY_ENABLED). 꺼져 있으면 아무것도 하지 않는다. 켜면 메일 서버와
 *                         frontendBaseUrl이 있어야 서버가 시작한다
 * @param correctionWindow 정정 알림으로 볼 최근 기간. 이보다 오래된 정정 버전은 새로 알리지 않는다
 * @param digestTopCount   아침 요약에 담는 추천 수(화면 첫 줄과 같은 3개)
 * @param batchSize        발송 작업이 한 번에 가져가는 묶음(사용자·종류) 수. 한 묶음의 행은 모두 한 통으로 보낸다
 * @param lease            발송 중 선점 시간. 넘도록 끝나지 않으면 보냈는지 모르는 것으로 보고 UNKNOWN으로 둔다
 * @param maxAttempts      메일 서버 연결·인증 실패의 최대 시도 수. 넘으면 FAILED
 * @param retryBackoff     연결·인증 실패 뒤 다시 시도하기까지 기다리는 시간
 * @param retention        끝난 행(SENT·CANCELLED·FAILED)을 남겨 두는 기간
 * @param frontendBaseUrl  메일 안 링크의 화면 주소(FRONTEND_BASE_URL, 끝 / 없이)
 * @param links            화면 경로. {noticeId}는 공고 ID로 바꾼다
 * @param correctionHours  정정 알림을 만드는 시간(서울). 밖에서 생긴 정정은 다음 시작 시각에 만든다
 */
@ConfigurationProperties(prefix = "sai42.notification.delivery")
public record NotificationDeliveryProperties(boolean enabled, Duration correctionWindow, int digestTopCount,
											 int batchSize, Duration lease, int maxAttempts,
											 Duration retryBackoff, Duration retention, String frontendBaseUrl,
											 Links links, CorrectionHours correctionHours) {

	/**
	 * @param notice          공고 상세(예: /notices/{noticeId})
	 * @param recommendations 추천 목록
	 * @param settings        알림 설정(수신 동의 철회 포함)
	 */
	public record Links(String notice, String recommendations, String settings) {
	}

	/**
	 * @param start        시작 시각(포함)
	 * @param end          끝 시각(포함 안 함)
	 * @param weekdaysOnly 월~금만(공휴일 달력은 없어 평일로 본다)
	 */
	public record CorrectionHours(LocalTime start, LocalTime end, boolean weekdaysOnly) {

		boolean contains(ZonedDateTime local) {
			DayOfWeek day = local.getDayOfWeek();
			if (weekdaysOnly && (day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY)) {
				return false;
			}
			LocalTime time = local.toLocalTime();
			return !time.isBefore(start) && time.isBefore(end);
		}
	}
}
