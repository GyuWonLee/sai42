package a509.sai42.company.affiliation;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import a509.sai42.company.affiliation.AffiliationEnums.Method;
import a509.sai42.company.affiliation.AffiliationEnums.RequestType;
import a509.sai42.company.affiliation.AffiliationEnums.Status;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 신청자 본인에게 보여주는 소속 확인·관리자 이의제기 요청(API 명세 6.6 상태 조회, 6.18). 제출 서류의 저장 위치·해시는 주지 않는다.
 *
 * @param autoResultReason      자동 확인 실패 사유(가입 때 자동 확인한 요청만)
 * @param reason                운영자가 남긴 반려·재제출 요청 사유. 없으면 null
 * @param claimReason           관리자 이의제기 신청 사유(ADMIN_CLAIM만). 소속 확인이면 null
 * @param requiredDocumentTypes 운영자가 재제출을 요청한 서류 종류. 없으면 빈 목록
 * @param documents             제출한 서류(회차·종류·시각)
 * @param documentsDueAt        서류 제출 기한(서류 제출 대기·재제출 요청일 때만). 지나면 요청이 만료된다
 * @param closeReason           닫힌 이유(REQUESTER_WITHDRAWN·SUBMISSION_DEADLINE_PASSED·OPERATOR_REJECTED 등). 진행 중·승인이면 null
 * @param version               요청 행 version
 */
public record AffiliationVerificationView(UUID verificationId, UUID companyId, RequestType requestType,
										  Method method, Status status, String autoResultReason, String reason,
										  String claimReason,
										  List<String> requiredDocumentTypes, List<SubmittedDocument> documents,
										  Instant documentsDueAt, Instant createdAt, Instant submittedAt,
										  Instant reviewedAt, Instant closedAt, String closeReason, long version) {

	static AffiliationVerificationView of(CompanyAffiliationRequest request, AffiliationDeadlines deadlines,
		JsonMapper jsonMapper) {
		JsonNode basis = jsonMapper.readTree(request.getVerificationBasisJson());
		return new AffiliationVerificationView(request.getId(), request.getCompanyId(), request.getRequestType(),
			request.getMethod(), request.getStatus(), request.getAutoResultReason(), request.getRejectionReason(),
			basis.path("claim").path("reason").asString(null), requiredDocumentTypes(basis),
			documents(jsonMapper.readTree(request.getSubmittedDocumentsJson())), deadlines.dueAt(request),
			request.getCreatedAt(), request.getSubmittedAt(), request.getReviewedAt(), request.getClosedAt(),
			request.getCloseReason(), request.getVersion());
	}

	// 운영자의 재제출 요청이 근거 JSON의 resubmission.requiredDocumentTypes에 남긴 값
	private static List<String> requiredDocumentTypes(JsonNode basis) {
		List<String> types = new ArrayList<>();
		basis.path("resubmission").path("requiredDocumentTypes").forEach(type -> types.add(type.asString()));
		return List.copyOf(types);
	}

	private static List<SubmittedDocument> documents(JsonNode items) {
		List<SubmittedDocument> documents = new ArrayList<>();
		items.forEach(item -> documents.add(new SubmittedDocument(item.path("document_type").asString(null),
			item.path("submission_no").asInt(), item.path("submitted_at").isString()
			? Instant.parse(item.path("submitted_at").asString()) : null)));
		return List.copyOf(documents);
	}

	/**
	 * @param documentType BUSINESS_LICENSE·EMPLOYMENT_EVIDENCE
	 * @param submissionNo 제출 회차(처음 1, 재제출마다 1씩 늘어남)
	 */
	public record SubmittedDocument(String documentType, int submissionNo, Instant submittedAt) {
	}
}
