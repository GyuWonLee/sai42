package a509.sai42.integration.storage;

/**
 * 저장 영역. 영역마다 경로 접두사를 분리한다.
 */
public enum StorageArea {

	// 기업 문서 업로드
	COMPANY_DOCUMENTS("company-documents", true),
	// 공고 첨부 원본
	NOTICE_ATTACHMENTS("notice-attachments", true),
	// 소속 확인 서류(민감). AI에 넘기지 않으므로 서명 URL을 발급하지 않는다.
	AFFILIATION_DOCUMENTS("affiliation-documents", false);

	private final String prefix;
	private final boolean signedUrlAllowed;

	StorageArea(String prefix, boolean signedUrlAllowed) {
		this.prefix = prefix;
		this.signedUrlAllowed = signedUrlAllowed;
	}

	public String prefix() {
		return prefix;
	}

	public boolean signedUrlAllowed() {
		return signedUrlAllowed;
	}
}
