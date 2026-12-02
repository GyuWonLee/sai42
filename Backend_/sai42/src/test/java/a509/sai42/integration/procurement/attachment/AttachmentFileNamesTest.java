package a509.sai42.integration.procurement.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import a509.sai42.integration.procurement.attachment.AttachmentFileNames.FileName;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;

class AttachmentFileNamesTest {

	@Test
	void 원천_API_파일명을_응답_파일명보다_먼저_쓰고_출처를_함께_돌려준다() {
		assertThat(AttachmentFileNames.select(spec("과업지시서.hwp"), "download.pdf"))
			.contains(new FileName("과업지시서.hwp", FileName.Origin.SOURCE_API));
	}

	@Test
	void 원천_파일명이_없거나_쓸_수_없으면_응답_파일명을_쓴다() {
		var fromResponse = new FileName("제안요청서.pdf", FileName.Origin.RESPONSE_HEADER);

		assertThat(AttachmentFileNames.select(spec(null), "제안요청서.pdf")).contains(fromResponse);
		assertThat(AttachmentFileNames.select(spec("/\u0000"), "제안요청서.pdf")).contains(fromResponse);
		assertThat(AttachmentFileNames.select(standardNotice(), "공고서.hwpx"))
			.contains(new FileName("공고서.hwpx", FileName.Origin.RESPONSE_HEADER));
	}

	@Test
	void 후보가_모두_없으면_대체_이름을_만들지_않는다() {
		assertThat(AttachmentFileNames.select(standardNotice(), null)).isEmpty();
		assertThat(AttachmentFileNames.select(spec(null), " ..\\ ")).isEmpty();
	}

	@Test
	void 고른_원문은_표시용_정제로_덮어쓰지_않는다() {
		var chosen = AttachmentFileNames.select(spec("붙임\\[1] 제안요청서\u202E.pdf"), null).orElseThrow();

		assertThat(chosen.name()).isEqualTo("붙임\\[1] 제안요청서\u202E.pdf");
		assertThat(chosen.displayName()).isEqualTo("[1] 제안요청서.pdf");
	}

	@Test
	void 원문은_NUL_제어_문자와_짝_없는_서로게이트만_뺀다() {
		assertThat(AttachmentFileNames.originalName("보고\r\n서\u0000.pdf\u007f")).contains("보고서.pdf");
		assertThat(AttachmentFileNames.originalName("이름\uD800.hwp")).contains("이름.hwp");
		assertThat(AttachmentFileNames.originalName("../../etc/passwd")).contains("../../etc/passwd");
		assertThat(AttachmentFileNames.originalName("invoice\u202Efdp.exe")).contains("invoice\u202Efdp.exe");
		assertThat(AttachmentFileNames.originalName("  앞뒤 공백.pdf ")).contains("  앞뒤 공백.pdf ");
		assertThat(AttachmentFileNames.originalName("😀.png")).contains("😀.png");
	}

	@Test
	void 원문이_공백뿐이면_빈_값이다() {
		assertThat(AttachmentFileNames.originalName(null)).isEmpty();
		assertThat(AttachmentFileNames.originalName(" \u0000\t ")).isEmpty();
	}

	@Test
	void 표시용_이름은_경로_구분자가_있으면_마지막_구간만_남긴다() {
		assertThat(AttachmentFileNames.displayName("../../etc/passwd")).contains("passwd");
		assertThat(AttachmentFileNames.displayName("C:\\temp\\과업 지시서.pdf")).contains("과업 지시서.pdf");
		assertThat(AttachmentFileNames.displayName("dir/")).isEmpty();
		assertThat(AttachmentFileNames.displayName("a/..")).isEmpty();
		assertThat(AttachmentFileNames.displayName("a/.")).isEmpty();
	}

	@Test
	void 표시용_이름은_제어_문자와_방향_전환_문자를_빼고_그_밖의_문자는_바꾸지_않는다() {
		assertThat(AttachmentFileNames.displayName("invoice\u202Efdp.exe")).contains("invoicefdp.exe");
		assertThat(AttachmentFileNames.displayName("\u0085 이름.hwp \t")).contains("이름.hwp");
		assertThat(AttachmentFileNames.displayName("[붙임1] 제안요청서(최종)_v2.0.pdf"))
			.contains("[붙임1] 제안요청서(최종)_v2.0.pdf");
		assertThat(AttachmentFileNames.displayName("a:b*?.pdf")).contains("a:b*?.pdf");
	}

	@Test
	void 대체_이름은_역할과_순번으로_만들고_만든_이름으로_표시한다() {
		assertThat(AttachmentFileNames.fallbackName(standardNotice()))
			.isEqualTo(new FileName("표준공고서", FileName.Origin.GENERATED));
		assertThat(AttachmentFileNames.fallbackName(specAt(3, null)))
			.isEqualTo(new FileName("규격서_3", FileName.Origin.GENERATED));
	}

	@Test
	void 저장_키_확장자는_원천_파일명의_마지막_확장자를_소문자로_읽는다() {
		assertThat(AttachmentFileNames.storageKeyExtension(spec("제안요청서.PDF"))).isEqualTo("pdf");
		assertThat(AttachmentFileNames.storageKeyExtension(spec("archive.tar.gz"))).isEqualTo("gz");
		assertThat(AttachmentFileNames.storageKeyExtension(spec("과업지시서.hwp"))).isEqualTo("hwp");
		assertThat(AttachmentFileNames.storageKeyExtension(spec("이름.abcdefghij"))).isEqualTo("abcdefghij");
		assertThat(AttachmentFileNames.storageKeyExtension(spec("C:\\dir.v2\\report.hwpx"))).isEqualTo("hwpx");
	}

	@Test
	void 다운로드_뒤에는_원천_파일명이_없으면_응답_파일명_확장자를_쓴다() {
		assertThat(AttachmentFileNames.storageKeyExtension(standardNotice(), "표준공고서_R26BK01.HWPX")).isEqualTo("hwpx");
		assertThat(AttachmentFileNames.storageKeyExtension(standardNotice(), null)).isEqualTo("bin");
		assertThat(AttachmentFileNames.storageKeyExtension(standardNotice(), "확장자없음")).isEqualTo("bin");
		// 원천 파일명이 있으면 응답 파일명보다 먼저
		assertThat(AttachmentFileNames.storageKeyExtension(spec("제안요청서.pdf"), "다른이름.hwp")).isEqualTo("pdf");
	}

	@Test
	void 저장_키_확장자가_없거나_맞지_않으면_bin이다() {
		assertThat(AttachmentFileNames.storageKeyExtension(standardNotice())).isEqualTo("bin");
		assertThat(AttachmentFileNames.storageKeyExtension(spec("확장자없음"))).isEqualTo("bin");
		assertThat(AttachmentFileNames.storageKeyExtension(spec("끝에점."))).isEqualTo("bin");
		assertThat(AttachmentFileNames.storageKeyExtension(spec(".hwp"))).isEqualTo("bin");
		assertThat(AttachmentFileNames.storageKeyExtension(spec("이름.한글"))).isEqualTo("bin");
		assertThat(AttachmentFileNames.storageKeyExtension(spec("이름.pdf_1"))).isEqualTo("bin");
		assertThat(AttachmentFileNames.storageKeyExtension(spec("이름.abcdefghijk"))).isEqualTo("bin");
		assertThat(AttachmentFileNames.storageKeyExtension(spec("report.pdf/"))).isEqualTo("bin");
	}

	@Test
	void 저장_키_확장자는_응답_파일명을_쓰지_않고_newKey가_받는_값이다() {
		var source = spec(null);

		assertThat(AttachmentFileNames.select(source, "공고.pdf")).isPresent();
		assertThat(AttachmentFileNames.storageKeyExtension(source)).isEqualTo("bin");
		assertThat(FileStorage.newKey(StorageArea.NOTICE_ATTACHMENTS, AttachmentFileNames.storageKeyExtension(source)))
			.endsWith(".bin");
	}

	private static NoticeAttachmentSource spec(String fileName) {
		return specAt(1, fileName);
	}

	private static NoticeAttachmentSource specAt(int slot, String fileName) {
		return new NoticeAttachmentSource(NoticeAttachmentRole.SPECIFICATION_ATTACHMENT, slot, "ntceSpecDocUrl" + slot,
			"https://www.g2b.go.kr/file/" + slot, fileName);
	}

	private static NoticeAttachmentSource standardNotice() {
		return new NoticeAttachmentSource(NoticeAttachmentRole.STANDARD_NOTICE, 0, "stdNtceDocUrl",
			"https://www.g2b.go.kr/file/std", null);
	}
}
