package a509.sai42.notice.query;

/**
 * 공고 목록 정렬(API 7.1 {@code sort}). 기본값은 명세에 없어 BE2가 {@link #PUBLISHED_DESC}로 둔다(확인 대상).
 * 정렬 키가 없는 항목(대표 마감 미확정·금액 미정)은 뒤로 보내고 같은 키 안에서는 공고 ID 오름차순이다.
 */
public enum NoticeSort {
	/** 대표 마감 빠른 순. 미확정(null)은 마지막 */
	DEADLINE_ASC,
	/** 공고 게시 시각 늦은 순. 없으면 마지막 */
	PUBLISHED_DESC,
	/** 추정금액 큰 순. 미정(null)은 마지막 */
	AMOUNT_DESC
}
