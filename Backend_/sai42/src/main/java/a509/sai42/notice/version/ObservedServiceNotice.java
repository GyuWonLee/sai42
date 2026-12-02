package a509.sai42.notice.version;

import java.util.Objects;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;

/**
 * 나라장터 용역 공고 목록 응답 1건을 공고 식별 키와 원천 차수로 읽은 것.
 *
 * <ul>
 *   <li>{@code source_system}: {@value #SOURCE_SYSTEM}. 같은 조달청 나라장터 원천을 BE1 {@code G2bVendorClient}가
 *       같은 값으로 기록한다(BE3 리뷰에서 확정, 2026-11-02).</li>
 *   <li>{@code source_record_key}·{@code notice_no}: {@code bidNtceNo}(NTC-001 공고번호 식별, BE3 확정 2026-11-02).</li>
 *   <li>{@code opportunity_kind}=PROCUREMENT, {@code unit_type}=ANNOUNCEMENT, {@code source_unit_key}=''(ERD 002 CHECK,
 *       BE3 확정 2026-11-02).</li>
 *   <li>원천 차수 {@code bidNtceOrd}는 003 {@code source_notice_order}로 원문 그대로 두고 내부 {@code revision_no}와 구분한다
 *       (BE3 확정 2026-11-02, 공식 명세: 필수, 3자리, 예 {@code 000}).
 *       숫자로 바꾸거나 정렬 키로 쓰지 않는다(ERD 003: 원천 차수는 정렬 키가 아님).</li>
 * </ul>
 *
 * <p>값은 원천 문자열 그대로다. 앞뒤 공백이 붙은 공고번호·차수는 조용히 다듬지 않고 거절한다(식별 키가 바뀌지 않게).</p>
 */
public record ObservedServiceNotice(NoticeIdentity identity, String sourceNoticeOrder, ServiceNoticeItem item) {

	public static final String SOURCE_SYSTEM = "G2B";

	public ObservedServiceNotice {
		Objects.requireNonNull(identity, "identity");
		Objects.requireNonNull(item, "item");
	}

	/**
	 * @throws InvalidSourceNoticeException 공고번호·차수가 없거나 공백이거나 앞뒤 공백이 붙어 있을 때
	 */
	public static ObservedServiceNotice from(ServiceNoticeItem item) {
		Objects.requireNonNull(item, "item");
		String noticeNo = requireExact(item.bidNtceNo(), "bidNtceNo");
		String order = requireExact(item.bidNtceOrd(), "bidNtceOrd");
		NoticeIdentity identity = new NoticeIdentity(SOURCE_SYSTEM, noticeNo, "",
				NoticeIdentity.OpportunityKind.PROCUREMENT, NoticeIdentity.UnitType.ANNOUNCEMENT, noticeNo);
		return new ObservedServiceNotice(identity, order, item);
	}

	/** 같은 공고·같은 차수인지 판정하는 키. */
	public OrderKey orderKey() {
		return new OrderKey(identity, sourceNoticeOrder);
	}

	private static String requireExact(String value, String field) {
		if (value == null || value.isBlank()) {
			throw new InvalidSourceNoticeException(field + "가 없거나 비어 있습니다.");
		}
		if (!value.equals(value.strip())) {
			throw new InvalidSourceNoticeException(field + "에 앞뒤 공백이 있습니다.");
		}
		return value;
	}

	public record OrderKey(NoticeIdentity identity, String sourceNoticeOrder) {
	}

	public static class InvalidSourceNoticeException extends IllegalArgumentException {

		public InvalidSourceNoticeException(String message) {
			super(message);
		}
	}
}
