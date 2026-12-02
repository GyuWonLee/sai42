package a509.sai42.notice.parse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.zip.CRC32;

import org.junit.jupiter.api.Test;

import a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;
import a509.sai42.notice.parse.NoticeDocumentParseScheduler.Candidate;

/** 확장자 없는 표준공고서(application/octet-stream)의 신고 형식을 파일 앞부분으로 정한다(11-15). */
class NoticeFileFormatSnifferTest {

	private static final String URI = "notice-attachments/2026/11/" + UUID.randomUUID() + ".bin";

	@Test
	void 파일_머리로_PDF_HWP_HWPX_PNG_JPEG를_구분하고_나머지는_OTHER다() {
		assertThat(NoticeFileFormatSniffer.sniff("%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII))).isEqualTo(FileFormat.PDF);
		// HWP는 OLE 머리 + FileHeader 서명까지 봐야 한다(옛 Word·Excel도 같은 OLE 머리)
		assertThat(NoticeFileFormatSniffer.sniff(ole("HWP Document File"))).isEqualTo(FileFormat.HWP);
		assertThat(NoticeFileFormatSniffer.sniff(ole("Microsoft Word-Dokument"))).isEqualTo(FileFormat.OTHER);
		assertThat(NoticeFileFormatSniffer.sniff(bytes(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1, 0, 0)))
			.isEqualTo(FileFormat.OTHER);
		assertThat(NoticeFileFormatSniffer.sniff(zipWithFirstEntry("mimetype", "application/hwp+zip"))).isEqualTo(FileFormat.HWPX);
		assertThat(NoticeFileFormatSniffer.sniff(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))).isEqualTo(FileFormat.PNG);
		assertThat(NoticeFileFormatSniffer.sniff(bytes(0xFF, 0xD8, 0xFF, 0xE0))).isEqualTo(FileFormat.JPEG);
		// 일반 ZIP(첨부 묶음)·mimetype 값이 다른 ZIP·짧은 파일·빈 값은 지금처럼 OTHER
		assertThat(NoticeFileFormatSniffer.sniff(zipWithFirstEntry("readme.txt", "application/hwp+zip"))).isEqualTo(FileFormat.OTHER);
		assertThat(NoticeFileFormatSniffer.sniff(zipWithFirstEntry("mimetype", "application/epub+zip"))).isEqualTo(FileFormat.OTHER);
		assertThat(NoticeFileFormatSniffer.sniff(bytes(0x50, 0x4B, 0x03, 0x04))).isEqualTo(FileFormat.OTHER);
		assertThat(NoticeFileFormatSniffer.sniff("hello".getBytes(StandardCharsets.US_ASCII))).isEqualTo(FileFormat.OTHER);
		assertThat(NoticeFileFormatSniffer.sniff(new byte[0])).isEqualTo(FileFormat.OTHER);
		assertThat(NoticeFileFormatSniffer.sniff(null)).isEqualTo(FileFormat.OTHER);
	}

	@Test
	void 확장자와_MIME으로_모를_때만_저장_파일_앞부분을_읽는다() {
		FileStorage storage = mock(FileStorage.class);
		when(storage.open(any(), anyString()))
			.thenReturn(new ByteArrayInputStream(zipWithFirstEntry("mimetype", "application/hwp+zip")));
		var scheduler = new NoticeDocumentParseScheduler(null, null, null, null, storage);

		assertThat(scheduler.declaredFormat(candidate("입찰공고서", "application/octet-stream", null)))
			.isEqualTo(FileFormat.HWPX);
		verify(storage).open(StorageArea.NOTICE_ATTACHMENTS, URI.substring("notice-attachments/".length()));
	}

	@Test
	void AI_판정_형식이_있으면_그것으로_신고하고_확장자가_있으면_파일을_읽지_않는다() {
		FileStorage storage = mock(FileStorage.class);
		var scheduler = new NoticeDocumentParseScheduler(null, null, null, null, storage);

		assertThat(scheduler.declaredFormat(candidate("입찰공고서", "application/octet-stream", "HWP"))).isEqualTo(FileFormat.HWP);
		assertThat(scheduler.declaredFormat(candidate("규격서.hwpx", "application/octet-stream", null))).isEqualTo(FileFormat.HWPX);
		verify(storage, never()).open(any(), anyString());
	}

	@Test
	void 저장_파일을_못_읽으면_지금처럼_OTHER로_신고한다() {
		FileStorage storage = mock(FileStorage.class);
		when(storage.open(any(), anyString())).thenThrow(new IllegalStateException("not found"));
		var scheduler = new NoticeDocumentParseScheduler(null, null, null, null, storage);

		assertThat(scheduler.declaredFormat(candidate("입찰공고서", "application/octet-stream", null))).isEqualTo(FileFormat.OTHER);
		// 저장소가 없거나(지정 DRAFT 모드 시험) 저장 위치가 없으면 읽지 않는다
		assertThat(new NoticeDocumentParseScheduler(null, null, null, null)
			.declaredFormat(candidate("입찰공고서", "application/octet-stream", null))).isEqualTo(FileFormat.OTHER);
	}

	private static Candidate candidate(String name, String mime, String detected) {
		return new Candidate(UUID.randomUUID(), name, 1, mime, true, detected, URI);
	}

	/** OLE 머리 뒤 몇 섹터 지나 스트림 내용(서명)이 있는 파일 앞부분. */
	private static byte[] ole(String streamContent) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(bytes(0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1));
		out.writeBytes(new byte[512 * 3]);
		out.writeBytes(streamContent.getBytes(StandardCharsets.US_ASCII));
		out.writeBytes(new byte[64]);
		return out.toByteArray();
	}

	private static byte[] bytes(int... values) {
		byte[] out = new byte[values.length];
		for (int i = 0; i < values.length; i++) {
			out[i] = (byte) values[i];
		}
		return out;
	}

	/** 압축 없는(STORED) 첫 항목을 가진 ZIP 앞부분(HWPX·EPUB 규칙과 같은 배치). */
	private static byte[] zipWithFirstEntry(String name, String content) {
		byte[] nameBytes = name.getBytes(StandardCharsets.US_ASCII);
		byte[] data = content.getBytes(StandardCharsets.US_ASCII);
		CRC32 crc = new CRC32();
		crc.update(data);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		out.writeBytes(bytes(0x50, 0x4B, 0x03, 0x04));
		le(out, 20, 2);
		le(out, 0, 2);
		le(out, 0, 2);
		le(out, 0, 4);
		le(out, crc.getValue(), 4);
		le(out, data.length, 4);
		le(out, data.length, 4);
		le(out, nameBytes.length, 2);
		le(out, 0, 2);
		out.writeBytes(nameBytes);
		out.writeBytes(data);
		out.writeBytes(new byte[40]);
		return out.toByteArray();
	}

	private static void le(ByteArrayOutputStream out, long value, int size) {
		for (int i = 0; i < size; i++) {
			out.write((int) (value >> (8 * i)) & 0xFF);
		}
	}
}
