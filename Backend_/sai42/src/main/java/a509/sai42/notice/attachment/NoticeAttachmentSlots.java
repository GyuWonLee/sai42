package a509.sai42.notice.attachment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 목록 응답 item 원문에서 읽은 첨부 슬롯. 등록({@link NoticeDocumentRegistrar})과 최종화 전 목록 해석 완료 판정
 * ({@link NoticeAttachmentInventory})이 같은 규칙을 쓰도록 한곳에 둔다.
 *
 * <ul>
 *   <li>규격서 {@code ntceSpecDocUrl1~10}·{@code ntceSpecFileNm1~10}: 둘 다 비어 있지 않은 문자열이면 등록 대상, 한쪽만 있으면
 *       건너뛴 슬롯(006 이름·상태 계약 미정), 둘 다 없으면 슬롯 없음.</li>
 *   <li>표준 공고서 {@code stdNtceDocUrl}: 비어 있지 않으면 등록 대상. 원천에 파일명 필드가 없으므로 006 이름은 BE2 대체 이름
 *       ({@code 표준공고서})을 쓴다(2026-11-05, {@link NoticeDocumentRegistrar}).</li>
 * </ul>
 *
 * @param specifications    등록 대상 규격서(번호 순)
 * @param partialSpecs      파일명·URL 중 하나만 있는 규격서 번호
 * @param standardNoticeUrl 표준 공고서 URL 원문. 없으면 null
 */
public record NoticeAttachmentSlots(List<Spec> specifications, List<Integer> partialSpecs, String standardNoticeUrl) {

	static final int SPEC_SLOTS = 10;
	static final String STANDARD_NOTICE_FIELD = "stdNtceDocUrl";

	public NoticeAttachmentSlots {
		specifications = List.copyOf(specifications);
		partialSpecs = List.copyOf(partialSpecs);
	}

	public static NoticeAttachmentSlots of(Map<String, Object> rawItem) {
		Objects.requireNonNull(rawItem, "rawItem");
		List<Spec> specs = new ArrayList<>();
		List<Integer> partial = new ArrayList<>();
		for (int slot = 1; slot <= SPEC_SLOTS; slot++) {
			Object url = rawItem.get("ntceSpecDocUrl" + slot);
			Object name = rawItem.get("ntceSpecFileNm" + slot);
			boolean hasUrl = present(url);
			boolean hasName = present(name);
			if (hasUrl && hasName) {
				specs.add(new Spec(slot, (String) name, (String) url));
			} else if (hasUrl || hasName) {
				partial.add(slot);
			}
		}
		Object standard = rawItem.get(STANDARD_NOTICE_FIELD);
		return new NoticeAttachmentSlots(specs, partial, present(standard) ? (String) standard : null);
	}

	/** 표준 공고서 URL이 있음 */
	public boolean standardNotice() {
		return standardNoticeUrl != null;
	}

	private static boolean present(Object value) {
		return value instanceof String text && !text.isBlank();
	}

	/** 등록 대상 규격서 한 건(원문 그대로). 006 {@code source_document_key}는 {@link #documentKey()}. */
	public record Spec(int slot, String name, String url) {

		public String documentKey() {
			return "ntceSpecDocUrl" + slot;
		}
	}
}
