package a509.sai42.company.affiliation;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.affiliation.AffiliationEnums.RequestType;
import a509.sai42.company.affiliation.AffiliationEnums.Status;
import a509.sai42.company.api.MembershipQueryService;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.user.UserRepository;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 운영자 승인으로 관리자 후보를 최초 관리자로 확정한다(API 명세 6.17·4.1 규칙 1·3·4, OPS-002). 운영자 API(PATCH APPROVE)가 부른다.
 * 한 트랜잭션에서 기업 행을 잠그고 다시 확인한 뒤:
 * <ol>
 *   <li>최초 관리자 확정({@link MembershipCommandService#confirmFirstAdmin}): 신청자의 후보 연결을 관리자로 올리고, 다른 후보는
 *       가입 승인 대기·가입 요청, 다른 진행 중 요청은 SUPERSEDED</li>
 *   <li>요청 APPROVED(처리 운영자·시각). 승인한 관리자가 회사 메일이면 그 등록 도메인을 기업의 확인 도메인으로 남긴다
 *       (operatorApproval.confirmedDomain, 무료 메일·플랫폼 도메인 제외). 제출 서류는 커밋 뒤 바로 파기</li>
 * </ol>
 * 감사 로그(141)와 운영자 배정은 운영자 API에서 붙인다.
 */
@Service
public class AffiliationApprovalService {

	private final MembershipQueryService memberships;
	private final MembershipCommandService membershipCommands;
	private final CompanyAffiliationRequestRepository requests;
	private final CompanyMemberRepository members;
	private final CompanyRepository companies;
	private final AffiliationDocumentDisposalJob disposal;
	private final AffiliationDeadlines deadlines;
	private final TransactionTemplate transactions;
	private final JsonMapper jsonMapper;
	private final Clock clock;
	private final UserRepository users;
	private final DomainMatcher domainMatcher;

	AffiliationApprovalService(MembershipQueryService memberships, MembershipCommandService membershipCommands,
		CompanyAffiliationRequestRepository requests, CompanyMemberRepository members, CompanyRepository companies,
		AffiliationDocumentDisposalJob disposal, AffiliationDeadlines deadlines, TransactionTemplate transactions,
		JsonMapper jsonMapper, Clock clock, UserRepository users, DomainMatcher domainMatcher) {
		this.users = users;
		this.domainMatcher = domainMatcher;
		this.memberships = memberships;
		this.membershipCommands = membershipCommands;
		this.requests = requests;
		this.members = members;
		this.companies = companies;
		this.disposal = disposal;
		this.deadlines = deadlines;
		this.transactions = transactions;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	/**
	 * @param version 운영자가 본 요청 version(먼저 처리됐으면 412)
	 * @return 승인된 요청
	 * @throws BusinessException 403 ROLE_NOT_ALLOWED(운영자 아님), 404(없는 요청), 409 AFFILIATION_VERIFICATION_CLOSED(종료·대체),
	 *                           409 STATE_CONFLICT(이의제기 요청·검토 대기 아님·관리자 있음·신청자가 후보 아님),
	 *                           412 VERSION_CONFLICT
	 */
	public AffiliationVerificationView approve(UUID operatorId, UUID verificationId, long version) {
		memberships.requireOperator(operatorId);
		// 잠글 기업을 알기 위해 먼저 읽는다(기업 행 → 요청 순으로 잠가 가입·철회와 순서를 맞춘다)
		UUID companyId = requireRequest(verificationId).getCompanyId();
		return transactions.execute(status -> {
			companies.findByIdForUpdate(companyId).orElseThrow();
			CompanyAffiliationRequest request = requireRequest(verificationId);
			approveLocked(request, operatorId, version);
			return AffiliationVerificationView.of(request, deadlines, jsonMapper);
		});
	}

	/**
	 * 기업 행을 잠근 트랜잭션 안에서 승인한다(운영자 처리 API가 배정·감사 로그와 같은 트랜잭션에서 부른다). 검사·처리는
	 * {@link #approve}와 같다.
	 */
	public void approveLocked(CompanyAffiliationRequest request, UUID operatorId, long version) {
		checkApprovable(request, version);
		Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
		CompanyMember admin = membershipCommands.confirmFirstAdmin(request.getRequesterUserId(),
			request.getCompanyId(), now);
		String confirmedDomain = users.findById(request.getRequesterUserId())
			.flatMap(user -> domainMatcher.companyEmailDomain(user.getEmailNormalized())).orElse(null);
		admin.markDomainVerified(confirmedDomain != null);
		request.approve(operatorId, now, withApproval(request.getVerificationBasisJson(), confirmedDomain,
			operatorId, now));
		requests.flush();
		disposal.disposeAfterCommit(request.getId());
	}

	// 근거 JSON에 운영자 승인 기록을 더한다. 확인 도메인은 이후 가입자의 domainVerified 비교에 쓴다(findConfirmedDomain)
	private String withApproval(String basisJson, String confirmedDomain, UUID operatorId, Instant approvedAt) {
		ObjectNode basis = (ObjectNode)jsonMapper.readTree(basisJson);
		basis.putObject("operatorApproval")
			.put("confirmedDomain", confirmedDomain)
			.put("reviewerUserId", operatorId.toString())
			.put("approvedAt", approvedAt.toString());
		return jsonMapper.writeValueAsString(basis);
	}

	/**
	 * 운영자 처리(승인·반려·재제출 요청) 공통 검사: 이의제기 요청 409, 종료 409 AFFILIATION_VERIFICATION_CLOSED,
	 * 검토 대기 아님 409, version 412.
	 */
	public static void checkReviewPending(CompanyAffiliationRequest request, long version) {
		checkReviewPending(request, RequestType.AFFILIATION, version);
	}

	/**
	 * 종류를 정한 운영자 처리 공통 검사(소속 확인 6.17·관리자 이의제기 6.18). 다른 종류 요청은 409.
	 */
	public static void checkReviewPending(CompanyAffiliationRequest request, RequestType requestType, long version) {
		if (request.getRequestType() != requestType) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, requestType == RequestType.AFFILIATION
				? "관리자 이의제기는 이 처리로 다룰 수 없습니다." : "소속 확인 요청은 이 처리로 다룰 수 없습니다.");
		}
		if (!request.getStatus().isOpen()) {
			throw new BusinessException(AffiliationErrorCode.AFFILIATION_VERIFICATION_CLOSED);
		}
		if (request.getStatus() != Status.OPERATOR_REVIEW_PENDING) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "서류를 제출해 운영자 검토를 기다리는 요청만 처리할 수 있습니다.");
		}
		if (request.getVersion() != version) {
			throw new BusinessException(CommonErrorCode.VERSION_CONFLICT);
		}
	}

	private void checkApprovable(CompanyAffiliationRequest request, long version) {
		checkReviewPending(request, version);
		if (members.existsCurrentAdmin(request.getCompanyId())) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "이미 기업 관리자가 있습니다.");
		}
		boolean candidate = members.findByUserIdAndEndedAtIsNull(request.getRequesterUserId())
			.filter(member -> member.isAdminCandidateOf(request.getCompanyId())).isPresent();
		if (!candidate) {
			throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "신청자가 이 기업의 관리자 후보가 아닙니다.");
		}
	}

	private CompanyAffiliationRequest requireRequest(UUID verificationId) {
		return requests.findById(verificationId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
	}
}
