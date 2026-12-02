package a509.sai42.notice.status;

/**
 * 공고 목록·상세 API의 status(API 명세 7.1·7.2). 저장값과 마감 정보로 계산하는 응답 상태이며 DB에 저장하지 않는다.
 */
public enum NoticeStatus {

	CANCELLED,
	OPEN,
	CLOSED,
	// 유효 마감 시각을 확정할 수 없음. OPEN/CLOSED로 치환하지 않는다.
	UNKNOWN
}
