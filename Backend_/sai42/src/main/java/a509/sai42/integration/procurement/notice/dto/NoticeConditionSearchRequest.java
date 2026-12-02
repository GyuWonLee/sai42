package a509.sai42.integration.procurement.notice.dto;

import java.time.Instant;
import java.util.Objects;

/**
 * 기초금액·면허제한·참가가능지역 조회 요청.
 *
 * <p>조회구분은 공식 참고자료(조달청 OpenAPI참고자료 나라장터 입찰공고정보서비스 1.2, 오퍼레이션 7·15·16)의
 * {@code inqryDiv} 두 가지다. 1은 기간(기초금액은 입력일시, 면허제한·참가가능지역은 등록일시) 조회,
 * 2는 입찰공고번호 조회다. 최대 조회 기간·최대 {@code numOfRows}는 문서에 없어 제한하지 않는다.</p>
 */
public record NoticeConditionSearchRequest(int pageNo, int numOfRows, Inquiry inquiry) {

	public NoticeConditionSearchRequest {
		if (pageNo < 1) {
			throw new IllegalArgumentException("pageNo는 1 이상이어야 합니다.");
		}
		if (numOfRows < 1) {
			throw new IllegalArgumentException("numOfRows는 1 이상이어야 합니다.");
		}
		Objects.requireNonNull(inquiry, "inquiry");
	}

	public sealed interface Inquiry {
	}

	/**
	 * {@code inqryDiv=1}. 시각은 UTC {@link Instant}로 받고 호출할 때 Asia/Seoul {@code YYYYMMDDHHMM}으로 바꾼다.
	 */
	public record ByPeriod(Instant from, Instant to) implements Inquiry {

		public ByPeriod {
			if (from == null || to == null) {
				throw new IllegalArgumentException("조회 시작·종료 시각은 필수입니다.");
			}
			if (from.isAfter(to)) {
				throw new IllegalArgumentException("조회 시작 시각은 종료 시각보다 늦을 수 없습니다.");
			}
		}
	}

	/**
	 * {@code inqryDiv=2}. 공고번호·차수는 원천 문자열 그대로 보낸다(차수 {@code 000}처럼 앞자리 0 유지).
	 * 면허제한·참가가능지역은 차수가 필수이고, 기초금액 조회에는 차수 파라미터가 없다(공식 문서).
	 *
	 * @param bidNtceOrd 입찰공고차수. 기초금액 조회에서는 null이어야 한다
	 */
	public record ByNotice(String bidNtceNo, String bidNtceOrd) implements Inquiry {

		public ByNotice {
			if (bidNtceNo == null || bidNtceNo.isBlank()) {
				throw new IllegalArgumentException("입찰공고번호는 필수입니다.");
			}
			if (bidNtceOrd != null && bidNtceOrd.isBlank()) {
				throw new IllegalArgumentException("입찰공고차수는 null이거나 공백이 아니어야 합니다.");
			}
		}
	}
}
