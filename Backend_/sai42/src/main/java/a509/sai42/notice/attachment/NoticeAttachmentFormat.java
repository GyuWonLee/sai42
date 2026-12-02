package a509.sai42.notice.attachment;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipInputStream;

import a509.sai42.integration.preview.PreviewSourceFormat;

/**
 * 공고 첨부의 보기 형식. 원천 Content-Type·파일 이름은 믿지 않고 내용(파일 서명)으로 판별한다(BE1 기업 문서와 같은 규칙).
 * <ul>
 *   <li>PDF {@code %PDF-}(앞 1024바이트 안), PNG·JPEG 서명 → 원본을 그대로 보여준다</li>
 *   <li>ZIP: 첫 항목 {@code mimetype}이 {@code application/hwp+zip}이면 HWPX, {@code word/document.xml}이 있으면 DOCX</li>
 *   <li>HWP5는 FileHeader·DocInfo·BodyText와 암호/배포제한 여부를 확인한다. 구형 DOC와 그 밖의 형식은 미지원</li>
 * </ul>
 * ZIP 안은 항목 이름만 읽고(HWPX mimetype만 내용 64바이트) 항목 수에 상한을 둔다.
 */
public enum NoticeAttachmentFormat {

	PDF("application/pdf", true),
	PNG("image/png", true),
	JPEG("image/jpeg", true),
	HWP("application/x-hwp", false),
	HWPX("application/hwp+zip", false),
	DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", false);

	private static final byte[] PDF_SIGNATURE = "%PDF-".getBytes(StandardCharsets.US_ASCII);
	private static final int HEAD = 1024;
	private static final byte[] PNG_SIGNATURE = {(byte)0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
	private static final byte[] JPEG_SIGNATURE = {(byte)0xFF, (byte)0xD8, (byte)0xFF};
	private static final byte[] ZIP_SIGNATURE = {'P', 'K', 0x03, 0x04};
	private static final String HWPX_MIMETYPE = "application/hwp+zip";
	private static final String DOCX_DOCUMENT = "word/document.xml";
	private static final int MAX_ZIP_ENTRIES = 2_000;

	private final String mediaType;
	private final boolean viewable;

	NoticeAttachmentFormat(String mediaType, boolean viewable) {
		this.mediaType = mediaType;
		this.viewable = viewable;
	}

	public String mediaType() {
		return mediaType;
	}

	/** 브라우저가 원본을 바로 보여줄 수 있으면 true(나머지는 PDF 변환본이 있어야 보인다). */
	public boolean viewable() {
		return viewable;
	}

	/** @return PDF로 바꿀 형식. 바로 보이는 형식이면 null */
	public PreviewSourceFormat previewSource() {
		return switch (this) {
			case HWPX -> PreviewSourceFormat.HWPX;
			case DOCX -> PreviewSourceFormat.DOCX;
			default -> null;
		};
	}

	/**
	 * 스트림 앞부분(ZIP이면 항목 이름)으로 형식을 판별한다. 스트림은 부르는 쪽이 닫는다.
	 *
	 * @return 판별한 형식. 보기 대상이 아니면 빈 값
	 */
	public static Optional<NoticeAttachmentFormat> detect(InputStream content) throws IOException {
		BufferedInputStream in = new BufferedInputStream(content, HEAD);
		in.mark(HEAD);
		byte[] head = in.readNBytes(HEAD);
		in.reset();
		if (startsWith(head, new byte[] {(byte)0xd0, (byte)0xcf, 0x11, (byte)0xe0, (byte)0xa1, (byte)0xb1, 0x1a, (byte)0xe1})) {
			return hwpFormat(in);
		}
		if (startsWith(head, PNG_SIGNATURE)) {
			return Optional.of(PNG);
		}
		if (startsWith(head, JPEG_SIGNATURE)) {
			return Optional.of(JPEG);
		}
		if (startsWith(head, ZIP_SIGNATURE)) {
			return zipFormat(in);
		}
		if (indexOf(head, PDF_SIGNATURE) >= 0) {
			return Optional.of(PDF);
		}
		return Optional.empty();
	}

	private static Optional<NoticeAttachmentFormat> hwpFormat(InputStream in) throws IOException {
        int maxBytes = 50 * 1024 * 1024;
        byte[] content = in.readNBytes(maxBytes + 1);
        if (content.length > maxBytes) return Optional.empty();
        try (POIFSFileSystem ole = new POIFSFileSystem(new ByteArrayInputStream(content))) {
            var dir = ole.getRoot();
            if (!dir.hasEntry("FileHeader") || !dir.hasEntry("DocInfo") || !dir.hasEntry("BodyText")
                || !dir.getEntry("BodyText").isDirectoryEntry()) return Optional.empty();
            try (var headerStream = dir.createDocumentInputStream("FileHeader")) {
                byte[] header = headerStream.readNBytes(40);
                if (header.length != 40 || !startsWith(header, "HWP Document File".getBytes(StandardCharsets.US_ASCII))
                    || header[35] != 5 || (header[36] & 6) != 0) return Optional.empty();
                return Optional.of(HWP);
            }
        } catch (IOException | IllegalArgumentException | IllegalStateException malformed) {
            return Optional.empty();
        }
    }

	private static Optional<NoticeAttachmentFormat> zipFormat(InputStream in) throws IOException {
		try (ZipInputStream zip = new ZipInputStream(in)) {
			ZipEntry entry;
			int count = 0;
			while ((entry = zip.getNextEntry()) != null && count++ < MAX_ZIP_ENTRIES) {
				if (count == 1 && "mimetype".equals(entry.getName())) {
					String text = new String(zip.readNBytes(64), StandardCharsets.US_ASCII).trim();
					if (HWPX_MIMETYPE.equals(text)) {
						return Optional.of(HWPX);
					}
				}
				if (DOCX_DOCUMENT.equals(entry.getName())) {
					return Optional.of(DOCX);
				}
			}
			return Optional.empty();
		} catch (ZipException e) {
			return Optional.empty();
		}
	}

	private static boolean startsWith(byte[] content, byte[] prefix) {
		return content.length >= prefix.length && Arrays.equals(content, 0, prefix.length, prefix, 0, prefix.length);
	}

	private static int indexOf(byte[] content, byte[] target) {
		for (int i = 0; i + target.length <= content.length; i++) {
			if (Arrays.equals(content, i, i + target.length, target, 0, target.length)) {
				return i;
			}
		}
		return -1;
	}
}
