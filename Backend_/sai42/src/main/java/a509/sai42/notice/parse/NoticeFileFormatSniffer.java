package a509.sai42.notice.parse;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat;

/**
 * 확장자도 MIME도 형식을 알려 주지 않는 첨부(나라장터 표준공고서: 확장자 없음 + application/octet-stream)의 신고 형식을
 * 파일 앞부분으로 정한다(11-15, 표준공고서가 OTHER로 신고돼 AI가 DECLARED_FORMAT_MISMATCH로 거절한 건).
 * <ul>
 *   <li>PDF: {@code %PDF-}</li>
 *   <li>HWP(5.x): OLE 복합 문서 머리 {@code D0 CF 11 E0 A1 B1 1A E1}이고, 읽은 앞부분 안에 FileHeader 스트림 서명
 *       {@code HWP Document File}이 있을 때만(AI 판정 기준과 같음, AI 11-15). OLE만 보이면 옛 Word·Excel일 수 있어 OTHER.</li>
 *   <li>HWPX: ZIP 첫 항목이 압축 없는 {@code mimetype}이고 값이 {@code application/hwp+zip}(OWPML 규칙).</li>
 *   <li>PNG·JPEG: 각 파일 머리.</li>
 * </ul>
 * 그 밖은 OTHER(지금과 같음). OTHER로 신고한 문서를 AI가 지원 형식으로 판정해 거절하면 다음 시도에서 그 형식으로 다시 보낸다.
 */
final class NoticeFileFormatSniffer {

	/**
	 * 판정에 읽는 앞부분 크기. ZIP 첫 항목(머리 30 + "mimetype" 8 + 값 19)과, HWP FileHeader 스트림(작은 스트림이라 보통
	 * 파일 앞쪽 섹터에 있다)을 덮는다. 이 안에서 서명을 못 찾으면 OTHER로 둔다.
	 */
	static final int HEAD_BYTES = 64 * 1024;

	private static final byte[] PDF = "%PDF-".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] OLE = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A,
		(byte) 0xE1};
	private static final byte[] ZIP = {0x50, 0x4B, 0x03, 0x04};
	private static final byte[] PNG = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
	private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
	private static final byte[] MIMETYPE = "mimetype".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] HWPX_MIME = "application/hwp+zip".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] HWP_SIGNATURE = "HWP Document File".getBytes(StandardCharsets.US_ASCII);

	private NoticeFileFormatSniffer() {
	}

	static FileFormat sniff(byte[] head) {
		if (head == null) {
			return FileFormat.OTHER;
		}
		if (startsWith(head, 0, PDF)) {
			return FileFormat.PDF;
		}
		if (startsWith(head, 0, OLE)) {
			return contains(head, HWP_SIGNATURE) ? FileFormat.HWP : FileFormat.OTHER;
		}
		if (startsWith(head, 0, PNG)) {
			return FileFormat.PNG;
		}
		if (startsWith(head, 0, JPEG)) {
			return FileFormat.JPEG;
		}
		if (startsWith(head, 0, ZIP) && head.length >= 30) {
			int method = u16(head, 8);
			int nameLength = u16(head, 26);
			int extraLength = u16(head, 28);
			int data = 30 + nameLength + extraLength;
			if (method == 0 && nameLength == MIMETYPE.length && startsWith(head, 30, MIMETYPE)
				&& startsWith(head, data, HWPX_MIME)) {
				return FileFormat.HWPX;
			}
		}
		return FileFormat.OTHER;
	}

	private static boolean startsWith(byte[] data, int offset, byte[] prefix) {
		return offset >= 0 && data.length >= offset + prefix.length
			&& Arrays.equals(data, offset, offset + prefix.length, prefix, 0, prefix.length);
	}

	private static boolean contains(byte[] data, byte[] needle) {
		for (int i = 0; i + needle.length <= data.length; i++) {
			if (startsWith(data, i, needle)) {
				return true;
			}
		}
		return false;
	}

	private static int u16(byte[] data, int offset) {
		return (data[offset] & 0xFF) | (data[offset + 1] & 0xFF) << 8;
	}
}
