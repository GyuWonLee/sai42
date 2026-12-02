package a509.sai42.notice.collection.input;

import java.util.Objects;

/**
 * 조건 조회 입력의 적용 여부.
 *
 * <p><b>v1에는 확인된 비적용 기준이 없다</b>(2026-11-04). 목록 필드로 비적용을 정하는 6-1 제안(예: {@code indstrytyLmtYn='N'}이면 면허제한
 * 비적용, {@code presmptPrce}·{@code asignBdgtAmt}가 비면 기초금액 비적용)은 공식 참고자료 1.2에 그 관계가 없고, 실호출 고정 자료
 * (R26BK01779921: 목록 {@code indstrytyLmtYn=N}인데 면허제한 1건, 추정가격·배정예산이 있는데 기초금액 0건)와 맞지 않아 쓰지 않는다.
 * 따라서 {@link #v1(NoticeLookupInput)}은 항상 조회 필요를 돌려준다. {@link NotApplicable}은 승인된 근거 규칙이 생겼을 때만 만든다.</p>
 */
public sealed interface LookupApplicability {

	/** 확인된 비적용 기준이 없어 조회가 필요하다는 사유 코드. */
	String NO_CONFIRMED_EXEMPTION_RULE = "NO_CONFIRMED_EXEMPTION_RULE";

	static LookupApplicability v1(NoticeLookupInput input) {
		Objects.requireNonNull(input, "input");
		return new Required(NO_CONFIRMED_EXEMPTION_RULE);
	}

	/** 조회가 필요하다. */
	record Required(String reasonCode) implements LookupApplicability {

		public Required {
			requireText(reasonCode, "reasonCode");
		}
	}

	/**
	 * 근거가 있는 비적용. 근거 규칙 식별자와 그 규칙이 본 원천 값을 함께 남긴다(015 reason_text 등에 기록할 값).
	 *
	 * @param ruleId   승인된 비적용 규칙 식별자
	 * @param evidence 규칙이 근거로 삼은 원천 값(예: 필드명=값)
	 */
	record NotApplicable(String ruleId, String evidence) implements LookupApplicability {

		public NotApplicable {
			requireText(ruleId, "ruleId");
			requireText(evidence, "evidence");
		}
	}

	private static void requireText(String value, String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException(name + "은(는) 비어 있을 수 없습니다.");
		}
	}
}
