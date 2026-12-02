package a509.sai42.company.document;

import a509.sai42.integration.preview.PreviewSourceFormat;

/**
 * 업로드를 받는 문서 형식(ERD 076 file_format). 서버가 내용으로 판별한다({@link DocumentFormatDetector}).
 * HWP(5.0)는 기업 자료함에서만 받는다. 파싱은 AI가 하고, 원본 보기용 PDF는 AI가 보관한 HWPX를 PDF 변환기로 바꾸거나
 * AI SDK가 만든 PDF를 쓴다({@link HwpNativePreview}).
 * 형식마다 저장 키 확장자(원본 파일 이름은 쓰지 않는다), 원본 보기 응답의 Content-Type, 브라우저가 바로 보여줄 수 있는지
 * (나머지는 변환본이 있어야 보인다)를 가진다.
 */
public enum DocumentFormat {

	PDF("pdf", "application/pdf", true),
	DOCX("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", false),
	HWPX("hwpx", "application/hwp+zip", false),
	HWP("hwp", "application/x-hwp", false),
	PNG("png", "image/png", true),
	JPEG("jpg", "image/jpeg", true);

	private final String extension;
	private final String mediaType;
	private final boolean viewable;

	DocumentFormat(String extension, String mediaType, boolean viewable) {
		this.extension = extension;
		this.mediaType = mediaType;
		this.viewable = viewable;
	}

	public String extension() {
		return extension;
	}

	public String mediaType() {
		return mediaType;
	}

	boolean viewable() {
		return viewable;
	}

	/** 원본 보기용 PDF 변환 대기(157)에 넣는 형식이면 true. HWPX·DOCX는 PDF 변환기, HWP는 AI 작업 결과를 거친다. */
	boolean needsPreview() {
		return previewSource() != null || this == HWP;
	}

	/**
	 * @return PDF 변환기로 바꿀 원본 형식. 바로 보이거나(PDF·이미지) 원본을 바로 바꿀 수 없으면(HWP, AI가 만든 HWPX를 거침) null
	 */
	PreviewSourceFormat previewSource() {
		return switch (this) {
			case HWPX -> PreviewSourceFormat.HWPX;
			case DOCX -> PreviewSourceFormat.DOCX;
			default -> null;
		};
	}
}
