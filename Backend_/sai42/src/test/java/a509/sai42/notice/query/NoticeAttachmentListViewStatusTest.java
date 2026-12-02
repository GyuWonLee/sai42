package a509.sai42.notice.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import a509.sai42.notice.query.NoticeAttachmentViewService.ViewStatus;

/**
 * 첨부 목록의 보기 상태 예측(FE 11-12): 판별 전이면 파일명 확장자로 미리 정한다. DOCX·HWPX는 변환기, HWP는 SDK 경로(AI 11-12
 * 공고 첨부 연결)가 켜져 있을 때 변환 대상이다.
 */
class NoticeAttachmentListViewStatusTest {

	@Test
	@SuppressWarnings("unchecked")
	void 판별_전이면_확장자로_바로_보기_변환_대상_미지원을_미리_정하고_확장자가_없으면_모른다() {
		ObjectProvider<a509.sai42.integration.preview.PdfPreviewConverter> withConverter = mock(ObjectProvider.class);
		when(withConverter.getIfAvailable()).thenReturn(mock(a509.sai42.integration.preview.PdfPreviewConverter.class));
		NoticeAttachmentViewService views = new NoticeAttachmentViewService(null, null, null, null, withConverter);

		assertThat(views.listViewStatus(null, "공고서.PDF")).isEqualTo(ViewStatus.ORIGINAL);
		assertThat(views.listViewStatus(null, "도면.jpg")).isEqualTo(ViewStatus.ORIGINAL);
		assertThat(views.listViewStatus(null, "과업지시서.docx")).isEqualTo(ViewStatus.CONVERSION_PENDING);
		assertThat(views.listViewStatus(null, "제안요청서.hwpx")).isEqualTo(ViewStatus.CONVERSION_PENDING);
		// 변환 대상이어도 READY를 미리 주지 않는다
		assertThat(views.listViewStatus(null, "제안요청서.hwpx")).isNotEqualTo(ViewStatus.CONVERSION_READY);
		// HWP SDK 경로가 없으면 미지원, 켜져 있으면 변환 대상(AI 11-12 공고 첨부 연결)
		assertThat(views.listViewStatus(null, "공고문.hwp")).isEqualTo(ViewStatus.NOT_SUPPORTED);
		a509.sai42.notice.attachment.NoticeHwpNativePreview hwp = mock(a509.sai42.notice.attachment.NoticeHwpNativePreview.class);
		when(hwp.enabled()).thenReturn(true);
		views.hwpPreview(hwp);
		assertThat(views.listViewStatus(null, "공고문.hwp")).isEqualTo(ViewStatus.CONVERSION_PENDING);
		assertThat(views.listViewStatus(null, "산출내역.xlsx")).isEqualTo(ViewStatus.NOT_SUPPORTED);
		assertThat(views.listViewStatus(null, "확장자없음")).isNull();
		assertThat(views.listViewStatus(null, null)).isNull();

		// 변환기가 없으면 DOCX·HWPX도 볼 수 없음
		ObjectProvider<a509.sai42.integration.preview.PdfPreviewConverter> none = mock(ObjectProvider.class);
		NoticeAttachmentViewService noConverter = new NoticeAttachmentViewService(null, null, null, null, none);
		assertThat(noConverter.listViewStatus(null, "과업지시서.docx")).isEqualTo(ViewStatus.NOT_SUPPORTED);
		assertThat(noConverter.listViewStatus(null, "공고서.pdf")).isEqualTo(ViewStatus.ORIGINAL);
	}
}
