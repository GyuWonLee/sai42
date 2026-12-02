package a509.sai42.notice.query;

/** API 7.1 {@code scope} 필터 값 = 124 {@code scope_status}(NTC-002 v1, 2026-11-06 연결). */
public enum NoticeScope {
	IN_SERVICE_SCOPE,
	OUT_OF_SERVICE_SCOPE,
	/** 경계 사례(추천 제외, 내부 검토) */
	REVIEW_REQUIRED
}
