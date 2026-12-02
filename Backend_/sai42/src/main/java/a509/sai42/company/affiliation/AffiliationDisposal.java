package a509.sai42.company.affiliation;

import java.time.Instant;

import a509.sai42.company.affiliation.AffiliationEnums.DisposalStatus;
import tools.jackson.databind.JsonNode;

/**
 * 제출 서류 파기 상태(126 disposal_*, OPS-004 파기 결과 확인). 실패 사유·시각은 아직 못 지운 서류 항목
 * (submitted_documents_json)에 적은 코드다. 원문·예외 메시지·저장 위치는 담지 않는다.
 *
 * @param attemptCount 지금까지 실패한 횟수
 * @param nextRetryAt  다음 자동 재시도 시각. 없으면 null
 * @param lastFailedAt 가장 최근 실패 시각. 실패한 적 없거나 다 지웠으면 null
 * @param lastError    그 실패 사유 코드({@link #STORAGE_DELETE_FAILED}·{@link #UNEXPECTED_ERROR}). 없으면 null
 */
public record AffiliationDisposal(DisposalStatus status, int attemptCount, Instant nextRetryAt, Instant lastFailedAt,
								  String lastError) {

	// 저장소에서 파일을 지우지 못함
	public static final String STORAGE_DELETE_FAILED = "STORAGE_DELETE_FAILED";
	// 그 밖의 오류(서류 목록 형식 등)
	public static final String UNEXPECTED_ERROR = "UNEXPECTED_ERROR";
	// 서류 항목의 실패 기록 키
	static final String ERROR = "disposal_error";
	static final String FAILED_AT = "disposal_failed_at";

	/**
	 * @param documents 제출 서류 목록(JSON 배열)
	 */
	public static AffiliationDisposal of(DisposalStatus status, int attemptCount, Instant nextRetryAt,
		JsonNode documents) {
		Instant lastFailedAt = null;
		String lastError = null;
		for (JsonNode item : documents) {
			String value = item.path(FAILED_AT).asString(null);
			Instant failedAt = value == null ? null : Instant.parse(value);
			if (failedAt != null && (lastFailedAt == null || failedAt.isAfter(lastFailedAt))) {
				lastFailedAt = failedAt;
				lastError = item.path(ERROR).asString(null);
			}
		}
		return new AffiliationDisposal(status, attemptCount, nextRetryAt, lastFailedAt, lastError);
	}
}
