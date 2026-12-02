package a509.sai42.integration.preview;

/**
 * PDF로 바꿀 수 있는 원본 형식. 변환기({@code convert.py})는 입력 파일 확장자로 형식을 안다.
 * HWP(바이너리)는 이 변환기가 바로 읽지 못해, AI가 만든 HWPX를 HWPX로 넘기거나 AI SDK PDF를 쓴다(기업 문서 {@code HwpNativePreview}).
 */
public enum PreviewSourceFormat {

	HWPX("hwpx"),
	DOCX("docx");

	private final String extension;

	PreviewSourceFormat(String extension) {
		this.extension = extension;
	}

	public String extension() {
		return extension;
	}
}
