package a509.sai42.company.affiliation.operator;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import a509.sai42.auth.session.LoginSessionStore;
import a509.sai42.common.analysis.AnalysisInvalidation;
import a509.sai42.common.analysis.AnalysisInvalidation.Target;
import a509.sai42.common.analysis.AnalysisInvalidator;
import a509.sai42.common.audit.OperatorAuditLogRepository;
import a509.sai42.common.entity.IdGenerator;
import a509.sai42.common.exception.BusinessException;
import a509.sai42.common.exception.CommonErrorCode;
import a509.sai42.company.CompanyRepository;
import a509.sai42.company.adminchange.AdminChangeHolds;
import a509.sai42.company.adminchange.AdminChangeHolds.Created;
import a509.sai42.company.affiliation.AdminClaimService;
import a509.sai42.company.affiliation.AffiliationApprovalService;
import a509.sai42.company.affiliation.AffiliationDocumentDisposalJob;
import a509.sai42.company.affiliation.AffiliationEnums.RequestType;
import a509.sai42.company.affiliation.CompanyAffiliationRequest;
import a509.sai42.company.affiliation.CompanyAffiliationRequestRepository;
import a509.sai42.company.affiliation.operator.OperatorAffiliationQueryService.Detail;
import a509.sai42.company.api.CompanyRole;
import a509.sai42.company.membership.CompanyMember;
import a509.sai42.company.membership.CompanyMemberRepository;
import a509.sai42.company.membership.MembershipCommandService;
import a509.sai42.company.membership.MembershipCommandService.ClaimTransfer;
import a509.sai42.company.profile.ProfileChangeOutbox.Cause;
import a509.sai42.company.profile.ProfileFinalizer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * 관리자 이의제기 인정(API 명세 6.18, ACC-010·011, OPS-003). 한 트랜잭션에서 아래 순서로 처리한다.
 * <ol>
 *   <li>분석 무효화(ADMIN_AUTHORITY_REVOKED, 옛 관리자 연결). 기업 잠금 전에 한다(잠금 순서). 실패하면 503, 전체 취소</li>
 *   <li>기업 행 잠금 → 요청 다시 검사·배정 → 지금 관리자가 옛 관리자인지·신청자가 아직 신청할 수 있는지 다시 확인</li>
 *   <li>관리자 교체(옛 관리자 강등, 연결 종료 선택, 신청자 관리자, 가입 요청 CANCELLED, 회원 이력)</li>
 *   <li>옛 관리자 자료 재확인 보류 → 보류를 뺀 프로필 재확정 + ADMIN_AUTHORITY_REVOKED 재분석 요청</li>
 *   <li>요청 APPROVED, 같은 기업의 다른 진행 중 이의제기 SUPERSEDED, 감사 로그</li>
 *   <li>커밋 뒤 제출 서류 파기, 연결을 끊은 옛 관리자 세션 정리(실패해도 권한은 DB로 이미 막힘)</li>
 * </ol>
 */
@Service
public class AdminClaimAcceptanceService {

	private static final Logger log = LoggerFactory.getLogger(AdminClaimAcceptanceService.class);
	// 감사 로그 행위·프로필 변경 사유·다른 이의제기 종료 사유(옛 관리자 연결 종료·가입 요청 취소 사유와 같은 값)
	static final String ACCEPTED = MembershipCommandService.ADMIN_CLAIM_ACCEPTED;
	private static final String INVALIDATION_REASON = "ADMIN_AUTHORITY_REVOKED";
	private static final String INVALIDATION_TARGET = "COMPANY_MEMBER";

	private final OperatorAccessAudit access;
	private final MembershipCommandService membershipCommands;
	private final CompanyAffiliationRequestRepository requests;
	private final CompanyMemberRepository members;
	private final CompanyRepository companies;
	private final AdminChangeHolds holds;
	private final ProfileFinalizer finalizer;
	private final AnalysisInvalidator invalidator;
	private final AffiliationDocumentDisposalJob disposal;
	private final OperatorAffiliationQueryService queries;
	private final OperatorAuditLogRepository auditLogs;
	private final LoginSessionStore sessions;
	private final TransactionTemplate transactions;
	private final JsonMapper jsonMapper;
	private final Clock clock;

	AdminClaimAcceptanceService(OperatorAccessAudit access, MembershipCommandService membershipCommands,
		CompanyAffiliationRequestRepository requests, CompanyMemberRepository members, CompanyRepository companies,
		AdminChangeHolds holds, ProfileFinalizer finalizer, AnalysisInvalidator invalidator,
		AffiliationDocumentDisposalJob disposal, OperatorAffiliationQueryService queries,
		OperatorAuditLogRepository auditLogs, LoginSessionStore sessions, TransactionTemplate transactions,
		JsonMapper jsonMapper, Clock clock) {
		this.access = access;
		this.membershipCommands = membershipCommands;
		this.requests = requests;
		this.members = members;
		this.companies = companies;
		this.holds = holds;
		this.finalizer = finalizer;
		this.invalidator = invalidator;
		this.disposal = disposal;
		this.queries = queries;
		this.auditLogs = auditLogs;
		this.sessions = sessions;
		this.transactions = transactions;
		this.jsonMapper = jsonMapper;
		this.clock = clock;
	}

	/**
	 * @param previousAdminAction 옛 관리자 처리(일반 회원으로 남김·연결 종료)
	 * @param reason              인정 사유
	 * @throws BusinessException 403, 404, 409 AFFILIATION_VERIFICATION_CLOSED, 409 STATE_CONFLICT(소속 확인 요청·검토 대기
	 *                           아님·다른 운영자·관리자 바뀜·신청할 수 없는 연결), 412 VERSION_CONFLICT,
	 *                           503 ANALYSIS_INVALIDATION_FAILED
	 */
	public Detail accept(UUID operatorId, UUID claimId, PreviousAdminAction previousAdminAction, String reason,
		long version) {
		access.requireOperator(operatorId, OperatorAffiliationQueryService.TARGET_TYPE, claimId);
		// 무효화 대상(옛 관리자 연결)을 알기 위해 잠그기 전에(트랜잭션 밖에서) 검사한다. 잠근 뒤 새로 읽어 다시 검사한다
		CompanyAffiliationRequest found = requests.findById(claimId)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.RESOURCE_NOT_FOUND));
		AffiliationApprovalService.checkReviewPending(found, RequestType.ADMIN_CLAIM, version);
		UUID companyId = found.getCompanyId();
		UUID previousAdminMemberId = currentAdmin(found).getId();
		return transactions.execute(status -> {
			Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
			invalidator.invalidate(new AnalysisInvalidation(IdGenerator.newId(), INVALIDATION_REASON, companyId,
				new Target(INVALIDATION_TARGET, previousAdminMemberId.toString()), now));
			companies.findByIdForUpdate(companyId).orElseThrow();
			CompanyAffiliationRequest request = requests.findById(claimId).orElseThrow();
			AffiliationApprovalService.checkReviewPending(request, RequestType.ADMIN_CLAIM, version);
			OperatorAffiliationDecisionService.claim(request, operatorId, access);
			// 무효화한 연결이 지금도 관리자여야 한다(그사이 이전·탈퇴·재가입이면 무효화 대상과 다르다)
			if (!currentAdmin(request).getId().equals(previousAdminMemberId)) {
				throw new BusinessException(CommonErrorCode.STATE_CONFLICT, "그사이 관리자가 바뀌었습니다.");
			}
			members.findByUserIdAndEndedAtIsNull(request.getRequesterUserId())
				.ifPresent(member -> AdminClaimService.checkClaimable(member, companyId));
			String before = state(request, null, null);
			boolean disconnect = previousAdminAction == PreviousAdminAction.DISCONNECT;
			ClaimTransfer transfer = membershipCommands.transferAdminByClaim(companyId,
				request.getPreviousAdminUserId(), request.getRequesterUserId(), disconnect, operatorId, now);
			Created held = holds.holdPreviousAdminData(companyId, claimId, request.getPreviousAdminUserId());
			finalizer.finalizeForMemberChange(companyId, ACCEPTED, operatorId,
				Cause.adminAuthorityRevoked(transfer.previousAdminMemberId()));
			request.approve(operatorId, now, withAcceptance(request.getVerificationBasisJson(), previousAdminAction,
				transfer, held, reason));
			supersedeOtherClaims(companyId, claimId, now);
			requests.flush();
			auditLogs.record(operatorId, companyId, OperatorAffiliationQueryService.TARGET_TYPE, claimId, ACCEPTED,
				before, state(request, previousAdminAction, held), reason);
			disposal.disposeAfterCommit(claimId);
			if (disconnect) {
				revokeSessionsAfterCommit(request.getPreviousAdminUserId());
			}
			return queries.view(request, operatorId);
		});
	}

	// 관리자가 바뀌어 같은 기업의 다른 진행 중 이의제기는 대상이 사라졌다. 제출 서류는 커밋 뒤 파기
	private void supersedeOtherClaims(UUID companyId, UUID claimId, Instant now) {
		requests.lockOpenByCompanyId(companyId).stream()
			.filter(other -> other.getRequestType() == RequestType.ADMIN_CLAIM && !other.getId().equals(claimId))
			.forEach(other -> {
				other.supersede(now, ACCEPTED);
				disposal.disposeAfterCommit(other.getId());
			});
	}

	// 다툼 대상 관리자가 아직 이 기업 관리자인 연결. 아니면 409(그사이 관리자 이전·탈퇴)
	private CompanyMember currentAdmin(CompanyAffiliationRequest request) {
		return members.findByUserIdAndEndedAtIsNull(request.getPreviousAdminUserId())
			.filter(member -> member.getCompanyId().equals(request.getCompanyId())
				&& member.getCompanyRole() == CompanyRole.ADMIN)
			.orElseThrow(() -> new BusinessException(CommonErrorCode.STATE_CONFLICT, "그사이 관리자가 바뀌었습니다."));
	}

	// 근거 JSON에 인정 기록(옛 관리자 처리·연결·보류 수·사유)을 더한다
	private String withAcceptance(String basisJson, PreviousAdminAction action, ClaimTransfer transfer, Created held,
		String reason) {
		ObjectNode basis = (ObjectNode)jsonMapper.readTree(basisJson);
		basis.putObject("acceptance")
			.put("previousAdminAction", action.name())
			.put("previousAdminMemberId", transfer.previousAdminMemberId().toString())
			.put("newAdminMemberId", transfer.newAdminMemberId().toString())
			.put("heldDocuments", held.documents())
			.put("heldItems", held.items())
			.put("reason", reason);
		return jsonMapper.writeValueAsString(basis);
	}

	private String state(CompanyAffiliationRequest request, PreviousAdminAction action, Created held) {
		ObjectNode state = jsonMapper.createObjectNode().put("status", request.getStatus().name());
		if (action != null) {
			state.put("previousAdminAction", action.name()).put("heldDocuments", held.documents())
				.put("heldItems", held.items());
		}
		return jsonMapper.writeValueAsString(state);
	}

	private void revokeSessionsAfterCommit(UUID userId) {
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCommit() {
				try {
					sessions.revokeAll(userId);
				} catch (RuntimeException e) {
					log.warn("연결을 끊은 옛 관리자 세션 정리 실패(권한은 DB로 차단됨) cause={}", e.getClass().getSimpleName());
				}
			}
		});
	}

	public enum PreviousAdminAction {
		// 일반 회원으로 남김
		KEEP_AS_MEMBER,
		// 기업 연결 종료
		DISCONNECT
	}
}
