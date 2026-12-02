package a509.sai42.company.affiliation.operator;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiFunction;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.audit.OperatorAuditLogRepository;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.AffiliationApprovalService;
import a509.sai42.company.affiliation.AffiliationDocumentDisposalJob;
import a509.sai42.company.affiliation.AffiliationEnums.RequestType;
import a509.sai42.company.affiliation.AffiliationEnums.SubmittedDocumentType;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.affiliation.operator.OperatorAffiliationQueryService.Detail;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * 운영자 소속 확인 처리(API 명세 6.17, OPS-002)와 관리자 이의제기 처리(6.18, OPS-003). 한 트랜잭션에서 기업 행을
 * 잠그고 요청을 다시 읽어 공통 검사(종류·종료·검토 대기·version) → 배정(맡은 운영자가 없으면 이 운영자, 다른 운영자면 409)
 * → 결정 처리 → 감사 로그. 이의제기 반려·재제출 요청은 신청자 연결을 바꾸지 않는다.
 * <ul>
 *   <li>승인: {@link AffiliationApprovalService#approveLocked}(최초 관리자 확정·도메인 기록·회원용 프로필·서류 파기)</li>
 *   <li>반려: 요청 REJECTED(사유·OPERATOR_REJECTED), 후보 연결 REJECTED(재신청 가능), 서류 파기</li>
 *   <li>재제출 요청: 요청 RESUBMISSION_REQUIRED(reviewed_at = 14일 기한 기준, 사유, 필요 서류), 후보 연결 AFFILIATION_REQUIRED</li>
 * </ul>
 */
@Service
public class OperatorAffiliationDecisionService {

	static final String APPROVED = "AFFILIATION_APPROVED";
	static final String REJECTED = "AFFILIATION_REJECTED";
	static final String RESUBMISSION_REQUESTED = "AFFILIATION_RESUBMISSION_REQUESTED";
	static final String CLAIM_REJECTED = "ADMIN_CLAIM_REJECTED";
	static final String CLAIM_RESUBMISSION_REQUESTED = "ADMIN_CLAIM_RESUBMISSION_REQUESTED";

	private final OperatorAccessAudit access;
	private final CompanyAffiliationRequestRepository requests;
	private final CompanyMemberRepository members;
	private final CompanyRepository companies;
	private final AffiliationApprovalService approvals;
	private final AffiliationDocumentDisposalJob disposal;
	private final OperatorAffiliationQueryService queries;
	private final OperatorAuditLogRepository auditLogs;
	private final TransactionTemplate transactions;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	OperatorAffiliationDecisionService(OperatorAccessAudit access, CompanyAffiliationRequestRepository requests,
		CompanyMemberRepository members, CompanyRepository companies, AffiliationApprovalService approvals,
		AffiliationDocumentDisposalJob disposal, OperatorAffiliationQueryService queries,
		OperatorAuditLogRepository auditLogs, TransactionTemplate transactions, JsonMapper jsonMapper, Clock clock) {
		this.access = access;
		this.requests = requests;
		this.members = members;
		this.companies = companies;
		this.approvals = approvals;
		this.disposal = disposal;
		this.queries = queries;
		this.auditLogs = auditLogs;
		this.transactions = transactions;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	/**
	 * @param reason                반려·재제출 요청 사유(승인이면 무시)
	 * @param requiredDocumentTypes 재제출 요청 때 다시 낼 서류(다른 결정이면 무시)
	 * @param version               운영자가 상세에서 받은 version
	 * @throws BusinessException 403, 404, 409 AFFILIATION_VERIFICATION_CLOSED, 409 STATE_CONFLICT, 412 VERSION_CONFLICT
	 */
	public Detail decide(UUID operatorId, UUID verificationId, Decision decision, String reason,
		List<SubmittedDocumentType> requiredDocumentTypes, long version) {
		return process(operatorId, verificationId, RequestType.AFFILIATION, version, (request, now) ->
			switch (decision) {
				case APPROVE -> {
					approvals.approveLocked(request, operatorId, version);
					yield new Outcome(APPROVED, null);
				}
				case REJECT -> {
					reject(request, operatorId, now, reason);
					candidate(request).ifPresent(CompanyMember::markAffiliationRejected);
					yield new Outcome(REJECTED, reason);
				}
				case REQUEST_RESUBMISSION -> {
					requestResubmission(request, operatorId, now, reason, requiredDocumentTypes);
					candidate(request).ifPresent(CompanyMember::markAffiliationRequired);
					yield new Outcome(RESUBMISSION_REQUESTED, reason);
				}
			});
	}

	/**
	 * 관리자 이의제기 반려·재제출 요청(API 명세 6.18, OPS-003). 신청자 연결을 바꾸지 않는다(관리자 후보 흐름과 다름).
	 * 인정은 권한 이전과 함께 {@link AdminClaimAcceptanceService}가 한다.
	 *
	 * @throws BusinessException 403, 404, 409 AFFILIATION_VERIFICATION_CLOSED, 409 STATE_CONFLICT(소속 확인 요청·검토
	 *                           대기 아님·다른 운영자), 412 VERSION_CONFLICT
	 */
	public Detail decideAdminClaim(UUID operatorId, UUID claimId, ClaimDecision decision, String reason,
		List<SubmittedDocumentType> requiredDocumentTypes, long version) {
		return process(operatorId, claimId, RequestType.ADMIN_CLAIM, version, (request, now) ->
			switch (decision) {
				case REJECT -> {
					reject(request, operatorId, now, reason);
					yield new Outcome(CLAIM_REJECTED, reason);
				}
				case REQUEST_RESUBMISSION -> {
					requestResubmission(request, operatorId, now, reason, requiredDocumentTypes);
					yield new Outcome(CLAIM_RESUBMISSION_REQUESTED, reason);
				}
				case ACCEPT -> throw new IllegalArgumentException("인정은 AdminClaimAcceptanceService로 처리한다.");
			});
	}

	// 공통: 기업 행 잠금 → 요청 다시 읽기 → 검사 → 배정 → 결정 → 감사 로그(한 트랜잭션)
	private Detail process(UUID operatorId, UUID requestId, RequestType requestType, long version,
		BiFunction<CompanyAffiliationRequest, Instant, Outcome> decision) {
		access.requireOperator(operatorId, OperatorAffiliationQueryService.TARGET_TYPE, requestId);
		// 잠글 기업을 알기 위해 먼저 읽는다(기업 행 → 요청 순으로 잠가 가입·철회·승인과 순서를 맞춘다)
		UUID companyId = requests.findById(requestId).map(CompanyAffiliationRequest::getCompanyId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		return transactions.execute(status -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			CompanyAffiliationRequest request = requests.findById(requestId).orElseThrow();
			AffiliationApprovalService.checkReviewPending(request, requestType, version);
			claim(request, operatorId, access);
			String before = state(request);
			Outcome outcome = decision.apply(request, clock.instant().truncatedTo(ChronoUnit.MICROS));
			requests.flush();
			auditLogs.record(operatorId, companyId, OperatorAffiliationQueryService.TARGET_TYPE, requestId,
				outcome.action(), before, state(request), outcome.reason());
			return queries.view(request, operatorId);
		});
	}

	// 반려: 요청 REJECTED, 제출 서류는 커밋 뒤 파기
	private void reject(CompanyAffiliationRequest request, UUID operatorId, Instant now, String reason) {
		request.reject(operatorId, now, reason);
		disposal.disposeAfterCommit(request.getId());
	}

	// 재제출 요청: reviewed_at이 14일 기한 기준, 필요 서류는 근거 JSON에 남긴다
	private void requestResubmission(CompanyAffiliationRequest request, UUID operatorId, Instant now, String reason,
		List<SubmittedDocumentType> requiredDocumentTypes) {
		request.requestResubmission(operatorId, now, reason,
			withResubmission(request.getVerificationBasisJson(), requiredDocumentTypes));
	}

	// 맡은 운영자가 없으면 이 운영자가 맡는다(상세를 열지 않고 바로 처리한 경우). 다른 운영자가 맡았으면 거부를 기록하고 409
	static void claim(CompanyAffiliationRequest request, UUID operatorId, OperatorAccessAudit access) {
		if (request.getAssignedOperatorId() == null) {
			request.assignTo(operatorId);
		} else if (!operatorId.equals(request.getAssignedOperatorId())) {
			throw access.assignedToOther(operatorId, request.getCompanyId(), request.getId());
		}
	}

	private Optional<CompanyMember> candidate(CompanyAffiliationRequest request) {
		return members.findByUserIdAndEndedAtIsNull(request.getRequesterUserId())
			.filter(member -> member.isAdminCandidateOf(request.getCompanyId()));
	}

	// 근거 JSON에 재제출 요청 서류를 남긴다. 신청자 상태 조회(6.6)의 requiredDocumentTypes가 이 값을 읽는다
	private String withResubmission(String basisJson, List<SubmittedDocumentType> requiredDocumentTypes) {
		ObjectNode basis = (ObjectNode)jsonMapper.readTree(basisJson);
		ArrayNode types = basis.putObject("resubmission").putArray("requiredDocumentTypes");
		requiredDocumentTypes.stream().distinct().forEach(type -> types.add(type.name()));
		return jsonMapper.writeValueAsString(basis);
	}

	private String state(CompanyAffiliationRequest request) {
		return jsonMapper.writeValueAsString(jsonMapper.createObjectNode().put("status", request.getStatus().name()));
	}

	/**
	 * @param reason 감사 로그 사유(승인이면 null)
	 */
	private record Outcome(String action, String reason) {
	}

	public enum Decision {
		APPROVE, REJECT, REQUEST_RESUBMISSION
	}

	/**
	 * 관리자 이의제기 결정. 인정(ACCEPT)은 권한 이전과 함께 {@link AdminClaimAcceptanceService}가 처리한다.
	 */
	public enum ClaimDecision {
		ACCEPT, REJECT, REQUEST_RESUBMISSION
	}
}
