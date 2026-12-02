package a509.sai42.company.document.processing;

import java.util.Set;

/**
	* 077 error_code로 남기는 자동 추출 미완료·보안 중단 사유(팀 지원표 company-document-support-v1). 보관은 정상이고 사용자는 직접 입력으로
	* 보낸다. 이 밖의 error_code는 처리 실패다.
	*/
public final class DocumentProcessingReasons {

	/** 지원표 판. 6.16 정보 요청·추천 안내가 같은 표를 쓰는지 맞추는 값 */
	public static final String SUPPORT_TABLE_VERSION = "company-document-support-v1";

	/** 자동 추출 미지원 문서 종류(PORTFOLIO·FINANCIAL·OTHER) */
	public static final String DOCUMENT_TYPE_UNSUPPORTED = "DOCUMENT_TYPE_UNSUPPORTED";
	/** AI가 읽지 못하는 파일 형식 */
	public static final String FILE_FORMAT_UNSUPPORTED = "FILE_FORMAT_UNSUPPORTED";
	/** 이미지(PNG·JPEG)인데 AI OCR이 꺼져 있음 */
	public static final String OCR_UNAVAILABLE = "OCR_UNAVAILABLE";
	/** 읽을 글자가 없음(OCR이 꺼진 스캔본 또는 빈 문서) */
	public static final String NO_READABLE_TEXT = "NO_READABLE_TEXT";
	/** AI가 문서를 읽다가 실패(같은 파일은 다시 해도 같음) */
	public static final String PARSE_FAILED = "PARSE_FAILED";
	/** 같은 기업의 같은 파일(내용 해시)에서 GMS 호출 수(자동·다시 처리·다시 올림 합계)를 다 써서 더 부르지 않음 */
	public static final String MODEL_CALL_LIMIT_REACHED = "MODEL_CALL_LIMIT_REACHED";

	/** GMS 호출 1번 예상 비용이 상한을 넘어 보내지 않음(근거를 잘라 보내지 않는다) */
	public static final String GMS_CALL_ESTIMATE_OVER_LIMIT = "GMS_CALL_ESTIMATE_OVER_LIMIT";
	/** 같은 기업의 같은 파일(내용 해시)의 GMS 누적 비용 한도에 닿아 더 부르지 않음(지우고 다시 올려도 이어서 셈) */
	public static final String GMS_DOCUMENT_BUDGET_REACHED = "GMS_DOCUMENT_BUDGET_REACHED";
	/** 요청에 최대 출력 토큰이 없어 예상 비용을 낼 수 없어 보내지 않음 */
	public static final String GMS_ESTIMATE_UNAVAILABLE = "GMS_ESTIMATE_UNAVAILABLE";

	/** 대기 사유(077 wait_reason): 기업 문서 GMS 하루 한도(한국 날짜)에 닿아 다음 날 이어서 함 */
	public static final String GMS_DAILY_LIMIT = "GMS_DAILY_LIMIT";
	/** 대기 사유: 기업 문서 GMS 누적 한도에 닿음(설정이 바뀌면 이어서 함) */
	public static final String GMS_TOTAL_LIMIT = "GMS_TOTAL_LIMIT";
	/** 대기 사유: 요청 모델의 단가가 설정되지 않음(단가 확인 없이 유료 실행하지 않는다) */
	public static final String GMS_PRICE_NOT_SET = "GMS_PRICE_NOT_SET";

	/** 원문은 읽혔지만 현재 마스킹 지원 범위에서 안전하게 보호할 수 없음. */
	public static final String MASKING_UNSUPPORTED = "MASKING_UNSUPPORTED";
	/** 전송 계약 검증 실패. 동일 내용의 사용자 재처리로 우회하지 않는다. */
	public static final String TRANSMISSION_SECURITY_REJECTED = "TRANSMISSION_SECURITY_REJECTED";

	public static String securityReason(String reason) {
		if (reason == null) return null;
		return switch (reason) {
			case "MASKING_UNSUPPORTED", "SECURITY_UNCLASSIFIED_INPUT", "SECURITY_BUSINESS_VALUE_AMBIGUOUS", "SECURITY_TABLE_METADATA" -> MASKING_UNSUPPORTED;
			default -> reason.equals(TRANSMISSION_SECURITY_REJECTED) || reason.startsWith("SECURITY_") ? TRANSMISSION_SECURITY_REJECTED : null;
		};
	}

	public static final Set<String> NOT_EXTRACTED = Set.of(DOCUMENT_TYPE_UNSUPPORTED, FILE_FORMAT_UNSUPPORTED,
		OCR_UNAVAILABLE, NO_READABLE_TEXT, PARSE_FAILED, MODEL_CALL_LIMIT_REACHED, MASKING_UNSUPPORTED, TRANSMISSION_SECURITY_REJECTED,
		GMS_CALL_ESTIMATE_OVER_LIMIT, GMS_DOCUMENT_BUDGET_REACHED, GMS_ESTIMATE_UNAVAILABLE);

	private DocumentProcessingReasons() {
	}
}
