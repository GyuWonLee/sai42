package a509.sai42.company.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

/**
 * 업로드 파일 형식 판별(내용 기준). 확장자·Content-Type은 판별에 쓰지 않는다.
 */
class DocumentFormatDetectorTest {

	@Test
	void PDF_PNG_JPEG는_서명으로_판별한다() {
		assertThat(DocumentFormatDetector.detect(bytes("%PDF-1.7\n본문"))).isEqualTo(DocumentFormat.PDF);
		// PDF는 앞부분에 다른 바이트가 조금 있어도 받는다(1024바이트 안)
		assertThat(DocumentFormatDetector.detect(bytes("\n\n%PDF-1.4"))).isEqualTo(DocumentFormat.PDF);
		assertThat(DocumentFormatDetector.detect(new byte[] {(byte)0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0}))
			.isEqualTo(DocumentFormat.PNG);
		// JPG·JPEG는 같은 서명이다
		assertThat(DocumentFormatDetector.detect(new byte[] {(byte)0xFF, (byte)0xD8, (byte)0xFF, (byte)0xE0}))
			.isEqualTo(DocumentFormat.JPEG);
	}

	@Test
	void ZIP은_안의_항목으로_HWPX와_DOCX를_구분한다() throws IOException {
		assertThat(DocumentFormatDetector.detect(zip("mimetype", "application/hwp+zip",
			"Contents/section0.xml", "<hs:sec/>"))).isEqualTo(DocumentFormat.HWPX);
		// mimetype이 없어도 본문 구역이 있으면 HWPX
		assertThat(DocumentFormatDetector.detect(zip("Contents/section0.xml", "<hs:sec/>")))
			.isEqualTo(DocumentFormat.HWPX);
		assertThat(DocumentFormatDetector.detect(zip("[Content_Types].xml", "<Types/>",
			"word/document.xml", "<w:document/>"))).isEqualTo(DocumentFormat.DOCX);
	}

	@Test
	void 일반_ZIP과_다른_오피스_문서는_받지_않는다() throws IOException {
		assertUnsupported(zip("readme.txt", "hello"));
		// 엑셀(xlsx)도 OOXML이지만 문서 본문이 없다
		assertUnsupported(zip("[Content_Types].xml", "<Types/>", "xl/workbook.xml", "<workbook/>"));
	}

	@Test
	void HWP와_구형_DOC_서명은_받지_않는다() {
		// OLE2 복합 문서(HWP 5.0, DOC)
		assertUnsupported(new byte[] {(byte)0xD0, (byte)0xCF, 0x11, (byte)0xE0, (byte)0xA1, (byte)0xB1, 0x1A,
			(byte)0xE1});
	}

	@Test
	void 확장자만_바꾼_파일과_빈_파일과_깨진_ZIP은_받지_않는다() {
		assertUnsupported(bytes("이름만 report.pdf인 텍스트"));
		assertUnsupported(new byte[0]);
		assertUnsupported(new byte[] {'P', 'K', 0x03, 0x04, 0, 0});
	}

	@Test
	void ZIP_안을_풀어_읽는_크기에_상한이_있다() throws IOException {
		// 압축하면 작지만 풀면 상한(200MB)을 넘는 항목
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.putNextEntry(new ZipEntry("bomb.bin"));
			byte[] zeros = new byte[1024 * 1024];
			for (int i = 0; i < 201; i++) {
				zip.write(zeros);
			}
			zip.closeEntry();
			zip.putNextEntry(new ZipEntry("word/document.xml"));
			zip.closeEntry();
		}
		assertUnsupported(out.toByteArray());
	}

	private static void assertUnsupported(byte[] content) {
		assertThatThrownBy(() -> DocumentFormatDetector.detect(content)).isInstanceOf(BusinessException.class)
			.extracting(e -> ((BusinessException)e).getErrorCode()).isEqualTo(CommonErrorCode.FILE_TYPE_NOT_SUPPORTED);
	}

	private static byte[] bytes(String text) {
		return text.getBytes(StandardCharsets.UTF_8);
	}

	// 이름·내용 쌍으로 ZIP을 만든다
	private static byte[] zip(String... entries) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			for (int i = 0; i < entries.length; i += 2) {
				zip.putNextEntry(new ZipEntry(entries[i]));
				zip.write(bytes(entries[i + 1]));
				zip.closeEntry();
			}
		}
		return out.toByteArray();
	}
}
