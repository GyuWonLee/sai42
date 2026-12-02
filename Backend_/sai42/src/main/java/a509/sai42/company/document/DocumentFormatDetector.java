package a509.sai42.company.document;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.apache.poi.poifs.filesystem.POIFSFileSystem;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;

/**
 * 업로드 파일의 형식을 내용(파일 서명)으로 판별한다. 확장자와 클라이언트 Content-Type은 믿지 않는다.
 * <ul>
 *   <li>PDF {@code %PDF-}(앞 1024바이트 안), PNG·JPEG 서명</li>
 *   <li>ZIP이면 안의 항목으로 HWPX(mimetype {@code application/hwp+zip})와 DOCX({@code word/document.xml})를 구분한다.
 *       그 밖의 ZIP은 받지 않는다</li>
 *   <li>OLE2는 기업 자료함({@code allowHwp})에서만 HWP 5.0(암호·배포용 제외)을 받는다. 그 밖의 OLE2(구형 DOC 등)와 소속 증빙의
 *       HWP, 그 밖의 형식은 415 FILE_TYPE_NOT_SUPPORTED</li>
 * </ul>
 * ZIP 안을 읽을 때는 항목 수와 풀어 읽는 크기에 상한을 둔다(압축 폭탄 방지).
 */
public final class DocumentFormatDetector {

	private static final byte[] PDF = "%PDF-".getBytes(StandardCharsets.US_ASCII);
	private static final int PDF_HEADER_WINDOW = 1024;
	private static final byte[] PNG = {(byte)0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
	private static final byte[] JPEG = {(byte)0xFF, (byte)0xD8, (byte)0xFF};
	private static final byte[] ZIP = {'P', 'K', 0x03, 0x04};
	private static final String HWPX_MIMETYPE = "application/hwp+zip";
	private static final String HWPX_SECTION = "Contents/section0.xml";
	private static final String DOCX_TYPES = "[Content_Types].xml";
	private static final String DOCX_DOCUMENT = "word/document.xml";
	// ZIP 안 읽기 상한
	private static final int MAX_ZIP_ENTRIES = 2_000;
	private static final long MAX_ZIP_INFLATED_BYTES = 200L * 1024 * 1024;

	private DocumentFormatDetector() {
	}

	/**
	 * @throws BusinessException 415 FILE_TYPE_NOT_SUPPORTED
	 */
	public static DocumentFormat detect(byte[] content) {
		return detect(content, false);
	}

	/** HWP 허용은 SDK 파싱이 연결된 기업 자료함에만 적용한다. */
	public static DocumentFormat detect(byte[] content, boolean allowHwp) {
		if (allowHwp && content.length >= 512 && (content[0] & 0xff) == 0xd0 && (content[1] & 0xff) == 0xcf) {
			return hwpFormat(content);
		}
		if (startsWith(content, PNG)) {
			return DocumentFormat.PNG;
		}
		if (startsWith(content, JPEG)) {
			return DocumentFormat.JPEG;
		}
		if (startsWith(content, ZIP)) {
			return zipFormat(content);
		}
		if (indexOf(content, PDF, PDF_HEADER_WINDOW) >= 0) {
			return DocumentFormat.PDF;
		}
		throw unsupported();
	}

	private static DocumentFormat hwpFormat(byte[] content) {
		try (POIFSFileSystem ole = new POIFSFileSystem(new ByteArrayInputStream(content))) {
			var root = ole.getRoot();
			if (!root.hasEntry("FileHeader") || !root.hasEntry("DocInfo") || !root.hasEntry("BodyText")) {
				throw unsupported();
			}
			try (var stream = root.createDocumentInputStream("FileHeader")) {
				byte[] header = stream.readNBytes(40);
				byte[] signature = "HWP Document File".getBytes(StandardCharsets.US_ASCII);
				if (header.length < 40 || !startsWith(header, signature) || header[35] != 5
					|| (header[36] & 6) != 0 || !root.getEntry("BodyText").isDirectoryEntry()) {
					throw unsupported();
				}
				return DocumentFormat.HWP;
			}
		} catch (IOException | IllegalArgumentException | IllegalStateException exception) {
			throw unsupported();
		}
	}

	private static DocumentFormat zipFormat(byte[] content) {
		Set<String> names = new HashSet<>();
		long inflated = 0;
		try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
			byte[] buffer = new byte[8192];
			ZipEntry entry;
			while ((entry = zip.getNextEntry()) != null) {
				if (names.size() >= MAX_ZIP_ENTRIES) {
					throw unsupported();
				}
				names.add(entry.getName());
				// HWPX는 첫 항목 mimetype에 형식을 적는다(OCF와 같은 방식)
				boolean mimetype = names.size() == 1 && "mimetype".equals(entry.getName());
				StringBuilder text = mimetype ? new StringBuilder() : null;
				int read;
				while ((read = zip.read(buffer)) > 0) {
					inflated += read;
					if (inflated > MAX_ZIP_INFLATED_BYTES) {
						throw unsupported();
					}
					if (text != null && text.length() < 100) {
						text.append(new String(buffer, 0, read, StandardCharsets.US_ASCII));
					}
				}
				if (text != null && HWPX_MIMETYPE.equals(text.toString().strip())) {
					return DocumentFormat.HWPX;
				}
			}
		} catch (IOException | IllegalArgumentException e) {
			throw unsupported();
		}
		if (names.contains(HWPX_SECTION)) {
			return DocumentFormat.HWPX;
		}
		if (names.contains(DOCX_TYPES) && names.contains(DOCX_DOCUMENT)) {
			return DocumentFormat.DOCX;
		}
		throw unsupported();
	}

	private static BusinessException unsupported() {
		return new BusinessException(CommonErrorCode.FILE_TYPE_NOT_SUPPORTED);
	}

	private static boolean startsWith(byte[] content, byte[] signature) {
		return content.length >= signature.length
			&& Arrays.equals(content, 0, signature.length, signature, 0, signature.length);
	}

	private static int indexOf(byte[] content, byte[] signature, int window) {
		int last = Math.min(content.length, window) - signature.length;
		for (int i = 0; i <= last; i++) {
			if (Arrays.equals(content, i, i + signature.length, signature, 0, signature.length)) {
				return i;
			}
		}
		return -1;
	}
}
