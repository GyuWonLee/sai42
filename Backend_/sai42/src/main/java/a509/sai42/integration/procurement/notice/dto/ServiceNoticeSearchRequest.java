package a509.sai42.integration.procurement.notice.dto;

import java.time.Instant;

/**
 * {@code getBidPblancListInfoServc}(입찰공고목록 용역조회) 요청.
 *
 * <p>기간 조회({@code inqryDiv=1})가 기본이고 실호출로 검증됐다. 조회 기간은 UTC {@link Instant}로 받고, 호출할 때
 * {@code Asia/Seoul} 기준 {@code yyyyMMddHHmm}(분 단위 절사)으로 변환한다.</p>
 *
 * <p>{@code noticeNo}가 있으면 공고번호 재확인 조회({@code inqryDiv=2} + {@code bidNtceNo}, NTC-001 재확인)다. 이 조회 방식은
 * 아직 실호출로 검증하지 않았으므로 재확인 스위치를 켜기 전에 1회 실호출로 확인한다. 조회 기간은 작업 기록용으로만 남고 요청에는
 * 넣지 않는다.</p>
 *
 * @param noticeNo 재확인할 공고번호({@code bidNtceNo}). 기간 조회면 null
 */
public record ServiceNoticeSearchRequest(
		int pageNo,
		int numOfRows,
		Instant inquiryFrom,
		Instant inquiryTo,
		String noticeNo
) {

	public ServiceNoticeSearchRequest {
		if (pageNo < 1) {
			throw new IllegalArgumentException("pageNo는 1 이상이어야 합니다.");
		}
		if (numOfRows < 1) {
			throw new IllegalArgumentException("numOfRows는 1 이상이어야 합니다.");
		}
		if (inquiryFrom == null || inquiryTo == null) {
			throw new IllegalArgumentException("조회 시작·종료 시각은 필수입니다.");
		}
		if (inquiryFrom.isAfter(inquiryTo)) {
			throw new IllegalArgumentException("조회 시작 시각은 종료 시각보다 늦을 수 없습니다.");
		}
		if (noticeNo != null && noticeNo.isBlank()) {
			throw new IllegalArgumentException("재확인 공고번호가 비었습니다.");
		}
	}

	/** 기간 조회. */
	public ServiceNoticeSearchRequest(int pageNo, int numOfRows, Instant inquiryFrom, Instant inquiryTo) {
		this(pageNo, numOfRows, inquiryFrom, inquiryTo, null);
	}

	public boolean byNoticeNo() {
		return noticeNo != null;
	}
}
