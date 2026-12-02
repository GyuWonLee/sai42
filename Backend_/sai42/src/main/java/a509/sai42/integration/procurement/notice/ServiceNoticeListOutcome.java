package a509.sai42.integration.procurement.notice;

/**
 * 정상 응답(resultCode {@code 00})의 결과 구분.
 *
 * <p>ERD {@code d_call_status}에는 {@link #WITH_DATA}가 {@code SUCCESS_WITH_DATA},
 * 나머지 두 값이 {@code SUCCESS_EMPTY}에 대응한다. 두 빈 결과를 구분하는 값은 ERD에 없으므로
 * 저장 시 필요하면 {@code response_metadata_json} 등에 따로 남긴다.</p>
 *
 * <p>{@link #PAGE_OUT_OF_RANGE}는 이번 응답 한 건에 대한 사실일 뿐 수집 완료를 뜻하지 않는다.
 * 수집 종료 판정(stop_rule)은 수집 작업이 검증된 규칙으로 결정한다.</p>
 */
public enum ServiceNoticeListOutcome {

	/** 공고가 1건 이상 담긴 페이지. */
	WITH_DATA,

	/** 조회 조건에 맞는 공고가 없음({@code totalCount = 0}). */
	NO_MATCHING_NOTICES,

	/** 공고는 있으나({@code totalCount > 0}) 요청한 페이지가 전체 범위를 벗어나 빈 페이지가 온 경우. */
	PAGE_OUT_OF_RANGE;

	public boolean isEmpty() {
		return this != WITH_DATA;
	}
}
