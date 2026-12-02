package a509.sai42.company.document;

/**
 * 원본 보기 상태. PDF·이미지는 원본을 그대로 보여주고, 나머지는 PDF 변환본이 있어야 보인다(변환
 * 대기·진행·완료·실패·미지원을 구분).
 */
public enum DocumentViewStatus {
	/** 브라우저가 원본을 바로 보여준다(PDF·PNG·JPEG). */
	ORIGINAL,
	CONVERSION_PENDING,
	CONVERSION_PROCESSING,
	/** 변환본 PDF로 보여준다. */
	CONVERSION_READY,
	CONVERSION_FAILED,
	/** 변환기가 없거나 변환할 수 없는 형식이다. */
	NOT_SUPPORTED
}
