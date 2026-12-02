package a509.sai42.company.document.processing;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;

import a509.sai42.integration.ai.parse.DocumentParseApiException;
import a509.sai42.integration.ai.parse.DocumentProcessContract.DocumentDomain;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileFormat;
import a509.sai42.integration.ai.parse.DocumentProcessContract.FileRef;
import a509.sai42.integration.ai.parse.DocumentProcessContract.Request;
import a509.sai42.integration.ai.parse.DocumentProcessVerifier.Correlation;
import a509.sai42.integration.storage.FileStorage;
import a509.sai42.integration.storage.StorageArea;

/**
 * 기업 문서 AI 파싱 요청(API 9.1) 만들기. 일반 처리(077 시도)와 색인 전용 재파싱이 같은 형식으로 보낸다.
 */
final class CompanyParseRequests {

	static final StorageArea AREA = StorageArea.COMPANY_DOCUMENTS;

	private CompanyParseRequests() {
	}

	/**
	 * 파일을 받을 서명 URL을 만들고 기업 문서 파싱 요청을 만든다.
	 *
	 * @param serviceJobId 077 시도 ID, 또는 색인 전용 재파싱 작업 ID
	 * @param attemptNo    문서별 번호 칸(075 ai_attempt_seq)에서 받은 AI attemptNo
	 */
	static Request company(FileStorage fileStorage, Duration signedUrlTtl, Instant now, String serviceJobId, int attemptNo,
		String documentId, long contentVersion, String companyId, String storageUri, String fileFormat, String originalName,
		long byteSize, String fileHash) {
		URI url = fileStorage.createSignedReadUrl(AREA, storageKey(storageUri), signedUrlTtl);
		return Request.company(serviceJobId, attemptNo, documentId, contentVersion, companyId, new FileRef(url.toString(),
			now.plus(signedUrlTtl), FileFormat.valueOf(fileFormat), fileName(originalName), byteSize, fileHash));
	}

	/** 결과 확인 때 AI 응답을 대조할 상관 필드(서명 URL 제외). */
	static Correlation correlation(String serviceJobId, int attemptNo, String documentId, long contentVersion,
		String fileHash) {
		return new Correlation(serviceJobId, attemptNo, DocumentDomain.COMPANY, documentId, contentVersion, null, fileHash);
	}

	/** 연결 실패·서버 오류·AI가 다시 해도 된다고 표시한 오류. */
	static boolean retryable(DocumentParseApiException e) {
		return DocumentParseApiException.TRANSPORT_ERROR.equals(e.code()) || Boolean.TRUE.equals(e.retryable())
			|| e.httpStatus() != null && e.httpStatus() >= 500;
	}

	private static String storageKey(String storageUri) {
		String prefix = AREA.prefix() + "/";
		if (storageUri == null || !storageUri.startsWith(prefix)) {
			throw new IllegalStateException("기업 문서 저장 위치가 없거나 다릅니다.");
		}
		return storageUri.substring(prefix.length());
	}

	// AI는 파일 이름 1~255자를 받는다
	private static String fileName(String originalName) {
		String name = originalName == null || originalName.isBlank() ? "document" : originalName;
		return name.length() > 255 ? name.substring(0, 255) : name;
	}
}
