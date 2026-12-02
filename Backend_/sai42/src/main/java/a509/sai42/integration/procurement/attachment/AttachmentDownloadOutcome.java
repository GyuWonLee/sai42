package a509.sai42.integration.procurement.attachment;

import java.net.URI;
import java.util.Objects;

import a509.sai42.integration.storage.StoredFile;

/**
 * 첨부 다운로드 결과. 저장 성공이면 저장소가 계산한 크기·SHA-256과 원천 Content-Type(가공하지 않음)을 담는다.
 */
public sealed interface AttachmentDownloadOutcome {

	/**
	 * @param file                저장 결과(영역·키·크기·SHA-256·원천 Content-Type)
	 * @param finalUri            리다이렉트를 따라간 뒤 실제로 받은 URI
	 * @param responseFileName    응답 Content-Disposition의 파일명. 없거나 해석할 수 없으면 null.
	 *                            006 {@code original_name}에 원천 API 파일명이 없을 때 저장 서비스가 쓸 후보이며,
	 *                            원천 서버가 준 값 그대로라 경로·표시용 정제는 쓰는 쪽이 한다
	 */
	record Stored(StoredFile file, URI finalUri, String responseFileName) implements AttachmentDownloadOutcome {

		public Stored {
			Objects.requireNonNull(file, "file");
			Objects.requireNonNull(finalUri, "finalUri");
		}
	}

	/**
	 * @param reason     실패 사유
	 * @param httpStatus 응답 상태 코드. 요청 전 거절·통신 오류면 null
	 */
	record Failed(AttachmentDownloadFailure reason, Integer httpStatus) implements AttachmentDownloadOutcome {

		public Failed {
			Objects.requireNonNull(reason, "reason");
		}

		public boolean retryable() {
			return reason.retryable();
		}
	}
}
