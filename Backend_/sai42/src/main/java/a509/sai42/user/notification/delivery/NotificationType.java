package a509.sai42.user.notification.delivery;

/**
 * 알림 메일 종류(ERD 147 notification_type, NTF-001·002).
 */
public enum NotificationType {

	/** 아침 추천 요약: 사용자가 고른 시각에 현재 노출 가능한 추천 상위 몇 개와 전체 개수 */
	MORNING_DIGEST,
	/** 마감 임박: 본인 저장 공고·현재 기업의 준비 공고 중 마감이 N일 안에 든 것 */
	DEADLINE_ALERT,
	/** 공고 정정: 같은 대상 공고에 저장·준비 시작 뒤 새 정정 버전이 확정된 것 */
	NOTICE_CORRECTION
}
