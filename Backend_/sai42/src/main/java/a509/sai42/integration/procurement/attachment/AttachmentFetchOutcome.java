package a509.sai42.integration.procurement.attachment;

import java.net.URI;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 첨부를 임시 파일로 받은 결과({@link NoticeAttachmentDownloader#fetch}). 저장소에는 아직 올리지 않았다.
 */
public sealed interface AttachmentFetchOutcome {

	/**
	 * @param file             받은 내용이 든 임시 파일. 호출한 쪽이 다 쓰면 지운다
	 * @param size             바이트 수(0보다 크다)
	 * @param sha256           내용의 SHA-256(소문자 16진수)
	 * @param contentType      원천 Content-Type 그대로. 없으면 null
	 * @param finalUri         리다이렉트를 따라간 뒤 실제로 받은 URI
	 * @param responseFileName 응답 Content-Disposition 파일명(원천 값 그대로). 없으면 null
	 */
	record Fetched(Path file, long size, String sha256, String contentType, URI finalUri, String responseFileName)
		implements AttachmentFetchOutcome {

		public Fetched {
			Objects.requireNonNull(file, "file");
			Objects.requireNonNull(sha256, "sha256");
			Objects.requireNonNull(finalUri, "finalUri");
			if (size <= 0) {
				throw new IllegalArgumentException("size must be positive");
			}
		}
	}

	/**
	 * @param reason     실패 사유
	 * @param httpStatus 응답 상태 코드. 요청 전 거절·통신 오류면 null
	 */
	record Failed(AttachmentDownloadFailure reason, Integer httpStatus) implements AttachmentFetchOutcome {

		public Failed {
			Objects.requireNonNull(reason, "reason");
		}
	}
}
