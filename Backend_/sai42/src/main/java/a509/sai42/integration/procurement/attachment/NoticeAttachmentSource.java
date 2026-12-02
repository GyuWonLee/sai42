package a509.sai42.integration.procurement.attachment;

import java.util.Objects;

/**
 * 공고 응답에서 꺼낸 첨부 1건의 원천 위치.
 *
 * @param role            원천 필드로 정한 역할
 * @param slot            표준 공고서는 0, 규격서는 1~10(필드 번호)
 * @param sourceFieldPath 원천 필드 이름(예: {@code ntceSpecDocUrl3}). 006 {@code source_document_key}·근거 위치의 기준
 * @param sourceUrl       원천 URL(앞뒤 공백만 제거, 그 밖에는 원문 그대로). 파일명은 있는데 URL이 비어 있으면 null이다.
 *                        이 경우도 실제 첨부 관측으로 남기고(누락·성공 처리 금지), 저장 단계에서 다운로드하지 않고 URL_MISSING으로 원인을 남긴다
 * @param sourceFileName  원천 API가 준 파일명(규격서는 {@code ntceSpecFileNm1~10}, 앞뒤 공백만 제거). 값이 없거나
 *                        표준 공고서처럼 원천 필드가 없으면 null. 006 {@code original_name}의 첫 후보다
 */
public record NoticeAttachmentSource(NoticeAttachmentRole role, int slot, String sourceFieldPath, String sourceUrl,
									 String sourceFileName) {

	public NoticeAttachmentSource {
		Objects.requireNonNull(role, "role");
		Objects.requireNonNull(sourceFieldPath, "sourceFieldPath");
		sourceUrl = sourceUrl == null || sourceUrl.isBlank() ? null : sourceUrl;
		sourceFileName = sourceFileName == null || sourceFileName.isBlank() ? null : sourceFileName.strip();
		if (sourceUrl == null && sourceFileName == null) {
			throw new IllegalArgumentException("URL과 파일명이 모두 비어 있으면 첨부가 아닙니다.");
		}
	}
}
