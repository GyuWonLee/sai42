package a509.sai42.notice.version;

import java.util.Objects;
import java.util.Set;

import a509.sai42.notice.version.CancellationJudgment.UndeterminedReason;

/**
 * 나라장터 용역 공고의 취소 판정기. 순수 함수이며 DB·외부 호출이 없다.
 *
 * <p>근거: 조달청 입찰공고정보서비스 참고자료 1.2 {@code getBidPblancListInfoServc} 응답의 {@code ntceKindNm}(공고종류명)
 * 설명 — "등록공고, 변경공고, 취소공고, 재공고 구분". 그 네 값만 공식 자료가 명시한 값이다. BE3 합의(2026-11-03):
 * 취소 필드는 정확한 값 비교, 미지 값·재확인 실패는 정상으로 확정하지 않고 판정 보류.</p>
 *
 * <ul>
 *   <li>{@value #CANCELLED_KIND}와 정확히 같으면 {@link CancellationJudgment.Kind#CANCELLED}.</li>
 *   <li>{@link #NORMAL_KINDS} 중 하나와 정확히 같으면 {@link CancellationJudgment.Kind#NORMAL}.</li>
 *   <li>그 밖(없음·빈 문자열·앞뒤 공백 변형·공식 자료에 없는 값)은 {@link CancellationJudgment.Kind#UNDETERMINED}.
 *       <b>취소 표시가 없다는 이유만으로 정상으로 보지 않는다.</b> 공식 자료 설명 문구에만 등장하는 "재입찰"은 값 목록에 없어
 *       UNDETERMINED다.</li>
 * </ul>
 *
 * <p>비교는 원문 그대로다(strip·대소문자·정규화 없음). 2026-10-26 실호출 고정 자료의 값은 모두 {@code 등록공고}이며
 * 실제 취소 응답은 아직 확보하지 못했다. 취소 응답의 형태(새 차수 여부·{@code chgNtceRsn})가 확인되면 이 판정기의 값 집합은
 * 바뀌지 않고 재확인 절차만 추가된다. 재확인 결과는 {@link #undetermined(ObservedServiceNotice, UndeterminedReason)}로 만든다.</p>
 */
public final class NoticeCancellationJudge {

	/** 공식 자료가 명시한 취소 값. */
	public static final String CANCELLED_KIND = "취소공고";

	/** 공식 자료가 명시한 취소 아닌 값. 이 집합은 공식 자료 개정 없이는 넓히지 않는다. */
	public static final Set<String> NORMAL_KINDS = Set.of("등록공고", "변경공고", "재공고");

	private NoticeCancellationJudge() {
	}

	public static CancellationJudgment judge(ObservedServiceNotice notice) {
		Objects.requireNonNull(notice, "notice");
		String kind = notice.item().ntceKindNm();
		if (kind == null || kind.isEmpty()) {
			return new UndeterminedJudgment(notice, kind, UndeterminedReason.KIND_MISSING);
		}
		if (CANCELLED_KIND.equals(kind)) {
			return new CancelledJudgment(notice, kind);
		}
		if (NORMAL_KINDS.contains(kind)) {
			return new NormalJudgment(notice, kind);
		}
		return new UndeterminedJudgment(notice, kind, UndeterminedReason.KIND_UNKNOWN);
	}

	/**
	 * 재확인 조회가 실패했거나 최초 관측과 달라 확정할 수 없을 때. 정상으로 되돌리는 경로는 없다(재확인 성공은 다시 {@link #judge}).
	 */
	public static CancellationJudgment undetermined(ObservedServiceNotice notice, UndeterminedReason reason) {
		Objects.requireNonNull(notice, "notice");
		Objects.requireNonNull(reason, "reason");
		return new UndeterminedJudgment(notice, notice.item().ntceKindNm(), reason);
	}
}
