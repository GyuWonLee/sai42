package a509.sai42.notice.attachment;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;

class NoticeAttachmentFormatTest {

	@Test
	void 내용으로_PDF_이미지_HWPX_DOCX를_판별하고_HWP와_그_밖의_ZIP은_판별하지_않는다() throws IOException {
		assertThat(detect("%PDF-1.7\n...".getBytes(StandardCharsets.US_ASCII))).contains(NoticeAttachmentFormat.PDF);
		assertThat(detect(new byte[] {(byte)0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n', 0}))
			.contains(NoticeAttachmentFormat.PNG);
		assertThat(detect(new byte[] {(byte)0xFF, (byte)0xD8, (byte)0xFF, 0})).contains(NoticeAttachmentFormat.JPEG);
		assertThat(detect(hwpx())).contains(NoticeAttachmentFormat.HWPX);
		assertThat(detect(zip("[Content_Types].xml", "_rels/.rels", "word/document.xml")))
			.contains(NoticeAttachmentFormat.DOCX);
		assertThat(detect(zip("a.txt"))).isEmpty();
		// HWP·구형 DOC(OLE2)
		assertThat(detect(new byte[] {(byte)0xD0, (byte)0xCF, 0x11, (byte)0xE0, (byte)0xA1, (byte)0xB1, 0x1A,
			(byte)0xE1})).isEmpty();
		assertThat(NoticeAttachmentFormat.HWPX.previewSource()).isNotNull();
		assertThat(NoticeAttachmentFormat.PDF.viewable()).isTrue();
	}

    @Test
    void hwp5_is_detected_but_legacy_doc_encrypted_and_distribution_formats_are_rejected() throws IOException {
        assertThat(detect(hwp(0))).contains(NoticeAttachmentFormat.HWP);
        assertThat(detect(hwp(2))).isEmpty();
        assertThat(detect(hwp(4))).isEmpty();
        try (var ole=new org.apache.poi.poifs.filesystem.POIFSFileSystem()) {
            ole.getRoot().createDocument("WordDocument",new ByteArrayInputStream(new byte[100]));
            var out=new ByteArrayOutputStream();ole.writeFilesystem(out);
            assertThat(detect(out.toByteArray())).isEmpty();
        }
    }

    static byte[] hwp(int flags) throws IOException {
        try (var ole=new org.apache.poi.poifs.filesystem.POIFSFileSystem()) {
            byte[] header=new byte[256];
            System.arraycopy("HWP Document File".getBytes(StandardCharsets.US_ASCII),0,header,0,17);
            header[35]=5;header[36]=(byte)flags;
            ole.getRoot().createDocument("FileHeader",new ByteArrayInputStream(header));
            ole.getRoot().createDocument("DocInfo",new ByteArrayInputStream(new byte[100]));
            ole.getRoot().createDirectory("BodyText").createDocument("Section0",new ByteArrayInputStream(new byte[100]));
            var out=new ByteArrayOutputStream();ole.writeFilesystem(out);return out.toByteArray();
        }
    }

	static byte[] hwpx() throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			zip.putNextEntry(new ZipEntry("mimetype"));
			zip.write("application/hwp+zip".getBytes(StandardCharsets.US_ASCII));
			zip.closeEntry();
			zip.putNextEntry(new ZipEntry("Contents/section0.xml"));
			zip.write("<x/>".getBytes(StandardCharsets.US_ASCII));
			zip.closeEntry();
		}
		return out.toByteArray();
	}

	private static byte[] zip(String... names) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(out)) {
			for (String name : names) {
				zip.putNextEntry(new ZipEntry(name));
				zip.write('x');
				zip.closeEntry();
			}
		}
		return out.toByteArray();
	}

	private static Optional<NoticeAttachmentFormat> detect(byte[] content) throws IOException {
		return NoticeAttachmentFormat.detect(new ByteArrayInputStream(content));
	}
}
