package a509.sai42.notice.status;

/**
 * 계산한 API status와 사유. 사유가 정의되지 않은 상태는 statusReason이 null이다(공통 직렬화 규칙에 따라 생략 또는 null).
 */
public record NoticeStatusResult(NoticeStatus status, NoticeStatusReason statusReason) {
}
