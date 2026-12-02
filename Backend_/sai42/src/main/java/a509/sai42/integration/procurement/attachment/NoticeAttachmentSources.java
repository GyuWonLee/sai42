package a509.sai42.integration.procurement.attachment;

import java.util.ArrayList;
import java.util.List;

import a509.sai42.integration.procurement.notice.dto.ServiceNoticeItem;

/**
 * 용역 공고 응답의 첨부 URL 필드를 원천 위치 순서(표준 공고서 → 규격서 1~10)로 꺼낸다.
 * URL과 파일명이 모두 없거나 공백이면 첨부가 없는 것으로 보고 건너뛴다. 규격서 파일명은 있는데 URL이 비어 있으면
 * 누락하지 않고 URL 없는 첨부 관측으로 남긴다(저장 단계에서 다운로드하지 않고 URL_MISSING). URL 형식 검증은 다운로드 단계에서 한다.
 * 규격서 파일명은 같은 번호의 {@code ntceSpecFileNm}에서 가져온다. 표준 공고서는 응답에 파일명 필드가 없다.
 */
public final class NoticeAttachmentSources {

	private NoticeAttachmentSources() {
	}

	public static List<NoticeAttachmentSource> from(ServiceNoticeItem item) {
		List<NoticeAttachmentSource> sources = new ArrayList<>();
		add(sources, NoticeAttachmentRole.STANDARD_NOTICE, 0, "stdNtceDocUrl", item.stdNtceDocUrl(), null);
		String[] specUrls = {
			item.ntceSpecDocUrl1(), item.ntceSpecDocUrl2(), item.ntceSpecDocUrl3(), item.ntceSpecDocUrl4(),
			item.ntceSpecDocUrl5(), item.ntceSpecDocUrl6(), item.ntceSpecDocUrl7(), item.ntceSpecDocUrl8(),
			item.ntceSpecDocUrl9(), item.ntceSpecDocUrl10()};
		String[] specFileNames = {
			item.ntceSpecFileNm1(), item.ntceSpecFileNm2(), item.ntceSpecFileNm3(), item.ntceSpecFileNm4(),
			item.ntceSpecFileNm5(), item.ntceSpecFileNm6(), item.ntceSpecFileNm7(), item.ntceSpecFileNm8(),
			item.ntceSpecFileNm9(), item.ntceSpecFileNm10()};
		for (int i = 0; i < specUrls.length; i++) {
			add(sources, NoticeAttachmentRole.SPECIFICATION_ATTACHMENT, i + 1, "ntceSpecDocUrl" + (i + 1), specUrls[i],
				specFileNames[i]);
		}
		return List.copyOf(sources);
	}

	private static void add(List<NoticeAttachmentSource> sources, NoticeAttachmentRole role, int slot,
		String fieldPath, String url, String fileName) {
		boolean hasUrl = url != null && !url.isBlank();
		boolean hasFileName = fileName != null && !fileName.isBlank();
		if (hasUrl || hasFileName) {
			sources.add(new NoticeAttachmentSource(role, slot, fieldPath, hasUrl ? url.strip() : null, fileName));
		}
	}
}
