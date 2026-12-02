package a509.sai42.integration.procurement.attachment;

/**
 * 원천 필드 위치로 정하는 첨부 역할. 006 {@code d_document_document_role}과 같은 두 값이다.
 * 파일명으로 내용(제안요청서 등)을 추측해 역할을 나누지 않는다.
 */
public enum NoticeAttachmentRole {

	/** 표준 공고서({@code stdNtceDocUrl}) */
	STANDARD_NOTICE,

	/** 공고 규격서 첨부({@code ntceSpecDocUrl1~10}) */
	SPECIFICATION_ATTACHMENT
}
