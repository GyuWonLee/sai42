package a509.sai42.common.analysis;

import java.time.Instant;
import java.util.UUID;

/**
 * 분석 무효화 요청(API 명세 10.2).
 *
 * @param invalidationId 호출한 쪽이 발급한 멱등 ID
 * @param reason         무효화 사유(예: COMPANY_PROFILE_ITEM_DELETED, COMPANY_DOCUMENT_DELETED)
 * @param target         지워진 근거
 */
public record AnalysisInvalidation(UUID invalidationId, String reason, UUID companyId, Target target,
								   Instant occurredAt) {

	/**
	 * @param type 근거 종류(예: COMPANY_PROFILE_ITEM, COMPANY_DOCUMENT)
	 */
	public record Target(String type, String id) {
	}
}
