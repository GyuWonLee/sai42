package a509.sai42.user.notification.delivery;

/**
 * 알림 발송 기록 상태(ERD 147 status).
 */
enum DeliveryStatus {

	/** 보낼 차례를 기다림(재시도 대기 포함) */
	QUEUED,
	/** 발송 작업이 가져가 보내는 중(선점 표시 있음) */
	SENDING,
	SENT,
	/** 보내지 않고 끝남(메일 서버 연결·인증 실패가 최대 시도를 넘었거나 메일을 만들지 못함) */
	FAILED,
	/** 보내기 전 조건이 맞지 않아 보내지 않음(사유는 last_error) */
	CANCELLED,
	/** 보냈는지 알 수 없음(전송 중 오류, 선점 시간 초과). 다시 보내지 않는다 */
	UNKNOWN
}
