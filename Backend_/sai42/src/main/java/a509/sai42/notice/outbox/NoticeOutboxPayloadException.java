package a509.sai42.notice.outbox;

import java.util.UUID;

/**
 * 139 {@code payload_json}을 10.1 요청 본문으로 읽지 못했을 때. 공통 발송기는 예외 종류·메시지를 {@code last_error}에 남기고
 * 재시도하므로, 일반 전달 오류(BE3 접수 실패·시간 초과)와 구분되는 코드 {@value #CODE}를 앞에 붙인다. 본문은 생성 후 불변이라
 * 재시도로 해결되지 않으며 운영 재처리(본문 점검) 대상이다.
 */
public class NoticeOutboxPayloadException extends RuntimeException {

	public static final String CODE = "PAYLOAD_DESERIALIZATION_FAILED";

	public NoticeOutboxPayloadException(UUID dispatchRequestId, Throwable cause) {
		super(CODE + " dispatchRequestId=" + dispatchRequestId + " cause=" + cause.getClass().getSimpleName(), cause);
	}
}
